//go:build linux || darwin || windows

package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
    "strings"
	"time"
)

type controllerStartupReceipt struct {
	SchemaVersion int `json:"schemaVersion"`
	ServiceID string `json:"serviceId"`
	Target string `json:"target"`
	Kind string `json:"kind"`
	SHA256 string `json:"sha256"`
	Contents []byte `json:"contents"`
	ManifestSHA256 string `json:"manifestSha256"`
	Policy string `json:"policy"`
	LoadedTarget string `json:"loadedTarget"`
	CommandSHA256 string `json:"commandSha256"`
}

func cmdControllerStartup(args []string) {
	flags := flag.NewFlagSet("controller-startup", flag.ContinueOnError)
	policy := flags.String("policy", "", "Explicit startup policy")
	if err := flags.Parse(args); err != nil { fmt.Fprintln(os.Stderr, err); os.Exit(2) }
	if *policy != "login" { fmt.Fprintln(os.Stderr, "Select User Login Startup Explicitly"); os.Exit(2) }
	if err := configureControllerStartup(); err != nil { fmt.Fprintln(os.Stderr, err); os.Exit(1) }
	if err := json.NewEncoder(os.Stdout).Encode(map[string]string{"state":"REGISTERED","policy":"USER_LOGIN"}); err != nil { fmt.Fprintln(os.Stderr, err); os.Exit(1) }
}

func configureControllerStartup() error {
	root, err := controllerInstallRoot()
	if err != nil { return err }
	unlock, err := controllerFileLock(filepath.Join(root, "install.lock"))
	if err != nil { return err }
	defer unlock()
	selection, err := readControllerSelection(root)
	if err != nil { return err }
	if selection == nil || selection.ServiceID == "" { return errors.New("Controller Service Must Be Enrolled Before Registering Startup") }
	release := filepath.Join(root, "releases", selection.ManifestSHA256)
	manifest, raw, err := readControllerModernManifest(filepath.Join(release, "manifest.json"), selection.ManifestSHA256)
	if err != nil { return err }
	if err := verifyControllerRelease(release, manifest, raw); err != nil { return err }
	layout, err := readControllerAccountLayout(root)
	if err != nil { return err }
	discovery, err := readControllerDiscovery(layout.RuntimePath)
	if err != nil { return err }
	info, err := inspectInstalledController(discovery)
	if err != nil { return err }
	if info.ServiceID != selection.ServiceID || info.Build != selection.BuildID { return errors.New("Controller Startup Identity Changed") }
	if err := requireControllerActiveSelection(layout.RuntimePath, selection, discovery, info); err != nil { return err }
	var workspaces []struct {
		Removing bool `json:"removing"`
		Features []struct { Owner string `json:"owner"`; Ready string `json:"ready"` } `json:"features"`
	}
	if err := controllerGET(discovery, "/controller/workspaces", &workspaces); err != nil { return err }
	enrolled := false
	for _, workspace := range workspaces {
		if workspace.Removing { return errors.New("Controller Workspace Removal Must Settle Before Registering Startup") }
		for _, feature := range workspace.Features {
			if feature.Owner == "DRAINING" || feature.Ready == "RECOVERY" { return errors.New("Controller Handoff Or Recovery Must Settle Before Registering Startup") }
			if feature.Owner == "SERVICE" { enrolled = true }
		}
	}
	if !enrolled { return errors.New("Controller Requires A Completed Service Enrollment Before Registering Startup") }
	java, _, _, err := controllerReleaseJava(release, manifest, selection, "", "", 0)
	if err != nil { return err }
	arguments := controllerArguments(release, layout, manifest, selection.LaunchID)
	return registerControllerStartup(root, selection, java, arguments, release, true)
}

func readControllerStartupReceipt(root string) (*controllerStartupReceipt, error) {
	path := filepath.Join(root, "startup.json")
	raw, err := readControllerBytes(path, 131072)
	if os.IsNotExist(err) { return nil, nil }
	if err != nil { return nil, err }
	if err := controllerSecurePath(path, false); err != nil { return nil, err }
	var receipt controllerStartupReceipt
	if err := json.Unmarshal(raw, &receipt); err != nil { return nil, err }
	if receipt.SchemaVersion != 1 || !controllerDigest(receipt.SHA256) || controllerBytesDigest(receipt.Contents) != receipt.SHA256 || receipt.ServiceID == "" && receipt.Policy != "ON_DEMAND" || receipt.Target == "" || !controllerDigest(receipt.ManifestSHA256) || receipt.Policy != "ON_DEMAND" && receipt.Policy != "USER_LOGIN" || !controllerDigest(receipt.CommandSHA256) {
		return nil, errors.New("Controller Startup Ownership Receipt Is Invalid")
	}
	return &receipt, nil
}

func controllerBytesDigest(raw []byte) string {
	digest := sha256.Sum256(raw)
	return hex.EncodeToString(digest[:])
}

func controllerStartupName(root string) string {
	return "restudio-controller-" + controllerBytesDigest([]byte(root))[:20]
}

func writeControllerStartupFile(path string, contents []byte, previous *controllerStartupReceipt) error {
	current, err := readControllerBytes(path, 65536)
	if err == nil {
		if previous == nil || previous.Target != path || previous.SHA256 != controllerBytesDigest(current) { return errors.New("Existing User Service Is Not Owned By This Controller") }
		if err := controllerSecurePath(path, false); err != nil { return err }
	} else if !os.IsNotExist(err) { return err }
	stage, err := os.CreateTemp(filepath.Dir(path), ".controller-startup-")
	if err != nil { return err }
	name := stage.Name()
	defer os.Remove(name)
	_, writeErr := stage.Write(contents)
	syncErr := stage.Sync()
	closeErr := stage.Close()
	if writeErr != nil { return writeErr }
	if syncErr != nil { return syncErr }
	if closeErr != nil { return closeErr }
	if err := controllerProtectNewPath(name, false); err != nil { return err }
	return replaceControllerFile(name, path)
}

func controllerCreateStartupParents(path string) error {
	return controllerStartupDirectory(filepath.Dir(path), true)
}

func controllerStartupDirectory(directory string, create bool) error {
	if info, err := os.Lstat(directory); err == nil {
		if !info.IsDir() {
			return fmt.Errorf("Controller Startup Directory Is Invalid (%q)", directory)
		}
		return controllerTrustedAncestors(directory)
	} else if !os.IsNotExist(err) {
		return err
	}
	if err := controllerStartupDirectory(filepath.Dir(directory), create); err != nil {
		return err
	}
	if !create {
		return nil
	}
	return controllerPrivateDirectory(directory)
}

type controllerOutput struct { bytes.Buffer }

func (output *controllerOutput) Write(raw []byte) (int, error) {
	if output.Len()+len(raw) > 65536 { return 0, errors.New("Controller Host Command Output Is Too Large") }
	return output.Buffer.Write(raw)
}

func runControllerHostCommand(executable string, arguments ...string) ([]byte, error) {
    environment, err := controllerHostEnvironment(executable)
    if err != nil { return nil,err }
    return runControllerHostWithEnvironment(executable,environment,arguments...)
}

func runControllerHostWithEnvironment(executable string, environment []string, arguments ...string) ([]byte, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
    command := exec.CommandContext(ctx, executable, arguments...)
    command.Env = environment
    var output controllerOutput
	command.Stdout = &output
	command.Stderr = &output
	if err := command.Run(); err != nil { return nil, fmt.Errorf("%w: %s", err, strings.TrimSpace(output.String())) }
	return output.Bytes(), nil
}

func controllerStartupPolicy(login bool,previous *controllerStartupReceipt) string {
	if login || previous != nil && previous.Policy == "USER_LOGIN" { return "USER_LOGIN" }
	return "ON_DEMAND"
}

func controllerCommandIdentity(java string,arguments []string,directory string) string {
	raw, _ := json.Marshal(struct { Java string `json:"java"`; Arguments []string `json:"arguments"`; Directory string `json:"directory"` }{java,arguments,directory})
	return controllerBytesDigest(raw)
}
