//go:build linux || darwin

package main

import (
	"bufio"
	"bytes"
	"context"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
	"time"
)

func TestControllerInstallWaitLeavesAccountAvailable(t *testing.T) {
	const contenderRoot = "RESTUDIO_TEST_CONTROLLER_INSTALL_LOCK"
	if root := os.Getenv(contenderRoot); root != "" {
		if _, err := os.Stdout.WriteString("waiting\n"); err != nil {
			t.Fatal(err)
		}
		account := &controllerAccountIdentity{LocatorDirectory: root}
		gate, install, err := lockControllerInstallation(account, root)
		if err != nil {
			t.Fatal(err)
		}
		install()
		gate()
		return
	}
	root := t.TempDir()
	if err := os.Chmod(root, 0700); err != nil {
		t.Fatal(err)
	}
	if err := controllerTrustedAncestors(root); err != nil {
		t.Skipf("test temporary storage is not trusted by the native broker: %v", err)
	}
	if err := os.WriteFile(filepath.Join(root, "account.gate"), nil, 0600); err != nil {
		t.Fatal(err)
	}
	install, err := controllerFileLock(filepath.Join(root, "install.lock"))
	if err != nil {
		t.Fatal(err)
	}
	defer func() {
		if install != nil {
			install()
		}
	}()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	child := exec.CommandContext(ctx, os.Args[0], "-test.run=^TestControllerInstallWaitLeavesAccountAvailable$")
	child.Env = append(os.Environ(), contenderRoot+"="+root)
	output, err := child.StdoutPipe()
	if err != nil {
		t.Fatal(err)
	}
	if err := child.Start(); err != nil {
		t.Fatal(err)
	}
	defer func() {
		if child.ProcessState == nil {
			cancel()
			_ = child.Wait()
		}
	}()
	if line, err := bufio.NewReader(output).ReadString('\n'); err != nil || line != "waiting\n" {
		t.Fatalf("contender did not reach the lock: %q %v", line, err)
	}
	time.Sleep(150 * time.Millisecond)
	available := make(chan error, 1)
	go func() {
		gate, err := controllerAccountLock(&controllerAccountIdentity{LocatorDirectory: root})
		if err == nil {
			gate()
		}
		available <- err
	}()
	select {
	case err := <-available:
		if err != nil {
			t.Fatal(err)
		}
	case <-time.After(time.Second):
		t.Fatal("contender kept the account gate while waiting for install.lock")
	}
	install()
	install = nil
	if err := child.Wait(); err != nil {
		t.Fatalf("contender did not acquire the lock after release: %v", err)
	}
}

func TestControllerClaimFloorProtectsSelectionAndRollback(t *testing.T) {
	root := t.TempDir()
	if err := os.Chmod(root, 0700); err != nil {
		t.Fatal(err)
	}
	if err := controllerTrustedAncestors(root); err != nil {
		t.Skipf("test temporary storage is not trusted by the native broker: %v", err)
	}
	runtimeDir := filepath.Join(root, "runtime")
	registry := filepath.Join(runtimeDir, "controller-state")
	if err := os.MkdirAll(registry, 0700); err != nil {
		t.Fatal(err)
	}
	selection := &controllerSelection{
		SchemaVersion: controllerClaimSelection, LaunchID: "6a154058-0216-4ccb-91b1-ad26b1924929",
		ManifestSHA256: strings.Repeat("1", 64), ReleaseID: "claim-release", BuildID: "claim-build",
		ServiceID: "3250796b-f371-40e6-b7fd-f442a8bce7cb", Epoch: "dc6fd333-349b-4861-89e3-b77ad66a6653",
		JavaPath: filepath.Join(root, "java"), JavaSHA256: strings.Repeat("2", 64), JavaBytes: 10, JavaMode: "EXISTING",
	}
	write := func(directory, name string, value any) {
		t.Helper()
		if err := writeControllerJSON(directory, name, value); err != nil {
			t.Fatal(err)
		}
	}
	write(registry, "registry.identity", map[string]any{"version": 3, "serviceId": selection.ServiceID, "revision": 1, "store": "controller.db"})
	prior := controllerRetirement{
		SchemaVersion: 2, ActivationID: "cf93cdea-8627-4ce9-8a6a-cdfbdb3a41a7", ServiceID: selection.ServiceID,
		Epoch: selection.Epoch, BuildID: selection.BuildID, ReleaseID: selection.ReleaseID, ManifestSHA256: selection.ManifestSHA256,
		OperationID: "338d8889-c8d7-42fe-823d-687f749e2ec9", State: "SETTLED",
	}
	writeReceipt := func(schema int) string {
		t.Helper()
		prior.SchemaVersion = schema
		fields := []string{strconv.Itoa(schema), prior.ActivationID, prior.ServiceID, prior.Epoch, prior.BuildID, prior.ReleaseID, prior.ManifestSHA256, prior.OperationID, prior.State, "0", "false"}
		prior.RecordSHA256 = controllerBytesDigest([]byte(strings.Join(fields, "\n") + "\n"))
		write(runtimeDir, "retirement.json", prior)
		verified, stamp, err := readControllerRetirement(runtimeDir)
		if err != nil || verified.SchemaVersion != schema {
			t.Fatalf("retirement was not verified: %v", err)
		}
		return stamp
	}
	writeReceipt(2)
	if service, err := controllerAdoptRuntime(root, runtimeDir); service != selection.ServiceID || err != nil {
		t.Fatalf("legacy settled runtime could not be adopted: %v", err)
	}
	stamp := writeReceipt(controllerClaimRetirement)
	if _, err := controllerAdoptRuntime(root, runtimeDir); err == nil || !strings.Contains(err.Error(), "Committed Selection") {
		t.Fatalf("enrolled runtime without selection was admitted: %v", err)
	}
	write(root, "selected.json", selection)
	committed, err := readControllerSelection(root)
	if err != nil || !committed.claims() {
		t.Fatalf("enrolled native selection could not be read: %v", err)
	}
	if err := requireControllerResumeSelection(committed, selection.ManifestSHA256, selection.LaunchID); err != nil {
		t.Fatal(err)
	}
	if err := requireControllerResumeSelection(committed, strings.Repeat("3", 64), ""); err == nil {
		t.Fatal("ordinary launch admitted an unqualified release")
	}
	legacy := *selection
	legacy.SchemaVersion = 1
	next := *selection
	next.Previous = selection.ManifestSHA256
	next.LaunchID = "b0c571ed-d508-4816-b187-f060495eefef"
	next.Epoch = ""
	write(root, "selected.json", next)
	write(root, "activation.pending.json", controllerActivation{SchemaVersion: 1, State: "SELECTED", Previous: &legacy, Next: &next})
	if _, _, err := resumeControllerActivation(root, &controllerAccountLayout{RuntimePath: runtimeDir}, &next, func() { t.Fatal("released account") }); err == nil || !strings.Contains(err.Error(), "Claim-Capable Owner") {
		t.Fatalf("resume admitted an ineligible previous owner: %v", err)
	}
	path := filepath.Join(root, "selected.json")
	before, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	if err := rollbackControllerActivation(root, runtimeDir, &legacy, &next, stamp); err == nil || !strings.Contains(err.Error(), "Claim-Capable Owner") {
		t.Fatalf("rollback admitted an ineligible previous owner: %v", err)
	}
	after, err := os.ReadFile(path)
	if err != nil || !bytes.Equal(before, after) {
		t.Fatalf("failed rollback changed the eligible selection: %v", err)
	}
}

func TestControllerSystemdStartupKeepsLiteralPathsAndCommandArguments(t *testing.T) {
	path := `/home/a $user%/with space/"quote"/back\slash`
	unit := string(controllerSystemdStartup("/usr/bin/java", []string{path}, path, path+"/controller.log", path+"/lib"))
	for _, line := range []string{
		`ExecStart="/usr/bin/java" "/home/a $$user%%/with space/\"quote\"/back\\slash"`,
		`WorkingDirectory=/home/a $user%%/with space/"quote"/back\slash`,
		`StandardOutput=append:/home/a $user%%/with space/"quote"/back\slash/controller.log`,
		`StandardError=append:/home/a $user%%/with space/"quote"/back\slash/controller.log`,
		`Environment="LD_LIBRARY_PATH=/home/a $user%%/with space/\"quote\"/back\\slash/lib"`,
	} {
		if !strings.Contains(unit, "\n"+line+"\n") {
			t.Fatalf("missing literal directive %q in %s", line, unit)
		}
	}
}
