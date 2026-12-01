//go:build windows

package main

import (
	"context"
	"io"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"golang.org/x/sys/windows"
)

func TestSecureAgentSecretFileUsesPrivateDACL(t *testing.T) {
	path := filepath.Join(t.TempDir(), "secret")
	if err := os.WriteFile(path, []byte("secret"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := secureAgentSecretFile(path); err != nil {
		t.Fatal(err)
	}
	user, err := windows.GetCurrentProcessToken().GetTokenUser()
	if err != nil {
		t.Fatal(err)
	}
	descriptor, err := windows.GetNamedSecurityInfo(path, windows.SE_FILE_OBJECT, windows.DACL_SECURITY_INFORMATION)
	if err != nil {
		t.Fatal(err)
	}
	if want := "(A;;FA;;;" + user.User.Sid.String() + ")"; !strings.Contains(descriptor.String(), want) {
		t.Fatalf("private DACL did not retain only the current user ACE: %s", descriptor.String())
	}
}

func TestSecureAgentSecretDirectoryProtectsChildren(t *testing.T) {
	path := t.TempDir()
	if err := secureAgentSecretDirectory(path); err != nil {
		t.Fatal(err)
	}
	user, err := windows.GetCurrentProcessToken().GetTokenUser()
	if err != nil {
		t.Fatal(err)
	}
	descriptor, err := windows.GetNamedSecurityInfo(path, windows.SE_FILE_OBJECT, windows.DACL_SECURITY_INFORMATION)
	if err != nil {
		t.Fatal(err)
	}
	if want := "(A;OICI;FA;;;" + user.User.Sid.String() + ")"; !strings.Contains(descriptor.String(), want) {
		t.Fatalf("private directory DACL did not protect child objects: %s", descriptor.String())
	}
}

func TestWindowsExecutionPeerPID(t *testing.T) {
	address := &net.UnixAddr{Name: filepath.Join(t.TempDir(), "peer.sock"), Net: "unix"}
	listener, err := net.ListenUnix("unix", address)
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	if err := listener.SetDeadline(time.Now().Add(5 * time.Second)); err != nil {
		t.Fatal(err)
	}
	client, err := net.DialUnix("unix", nil, address)
	if err != nil {
		t.Fatal(err)
	}
	defer client.Close()
	server, err := listener.AcceptUnix()
	if err != nil {
		t.Fatal(err)
	}
	defer server.Close()
	pid, err := executionPeer(server)
	if err != nil || pid != os.Getpid() {
		t.Fatalf("Windows execution peer got PID %d and error %v, want PID %d", pid, err, os.Getpid())
	}
}

func TestWindowsExecutionConsoleWithRedirectedOutput(t *testing.T) {
	const childMode = "RESTUDIO_TEST_REDIRECTED_CONPTY_CHILD"
	const marker = "WINDOWS_CONPTY_OUTPUT_MARKER"
	if os.Getenv(childMode) == "" {
		ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
		defer cancel()
		command := exec.CommandContext(ctx, os.Args[0], "-test.run=^TestWindowsExecutionConsoleWithRedirectedOutput$")
		command.Env = append(os.Environ(), childMode+"=1")
		output, err := command.CombinedOutput()
		if err != nil || strings.Contains(string(output), marker) {
			t.Fatalf("redirected console test failed: %v\n%s", err, output)
		}
		return
	}

	library, err := loadConpty("kernel32.dll")
	if err != nil {
		t.Fatal(err)
	}
	console, err := newExecutionConsole(windows.Coord{X: 80, Y: 24}, library)
	if err != nil {
		t.Fatal(err)
	}
	defer console.output.Close()
	defer console.close()
	drained := make(chan string, 1)
	go func() {
		output, _ := io.ReadAll(io.LimitReader(console.output, 4096))
		drained <- string(output)
	}()
	command := exec.Command(filepath.Join(os.Getenv("SystemRoot"), "System32", "cmd.exe"), "/D", "/C", "echo "+marker)
	command.Dir = t.TempDir()
	child, err := console.launch(command)
	if err != nil {
		t.Fatal(err)
	}
	defer windows.CloseHandle(child.Process)
	defer windows.CloseHandle(child.Thread)
	if _, err := windows.ResumeThread(child.Thread); err != nil {
		t.Fatal(err)
	}
	if state, err := windows.WaitForSingleObject(child.Process, 5000); err != nil || state != windows.WAIT_OBJECT_0 {
		t.Fatalf("console child did not exit: %d, %v", state, err)
	}
	console.close()
	select {
	case output := <-drained:
		if !strings.Contains(output, marker) {
			t.Fatalf("ConPTY did not capture stdout: %q", output)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("ConPTY output did not drain")
	}
}

func TestAgentProcessJobTerminatesProcess(t *testing.T) {
	job, err := newAgentProcessJob()
	if err != nil {
		t.Fatal(err)
	}
	command := exec.Command("ping.exe", "-t", "127.0.0.1")
	if err := command.Start(); err != nil {
		_ = job.close()
		t.Fatal(err)
	}
	if err := job.assignProcess(command.Process.Pid); err != nil {
		_ = command.Process.Kill()
		_ = command.Wait()
		_ = job.close()
		t.Fatal(err)
	}
	if err := job.close(); err != nil {
		_ = command.Process.Kill()
		_ = command.Wait()
		t.Fatal(err)
	}
	done := make(chan error, 1)
	go func() {
		done <- command.Wait()
	}()
	select {
	case <-done:
	case <-time.After(5 * time.Second):
		_ = command.Process.Kill()
		<-done
		t.Fatal("job close did not terminate the process promptly")
	}
}

func TestAgentPersistedSecretsUsePrivateDACL(t *testing.T) {
	directory := t.TempDir()
	tokenPath := filepath.Join(directory, "token", "value")
	if _, err := loadAgentToken(tokenPath); err != nil {
		t.Fatal(err)
	}
	credentialPath := filepath.Join(directory, "credential", "value")
	if err := saveAgentCredential(credentialPath, "device-credential-0123456789"); err != nil {
		t.Fatal(err)
	}
	user, err := windows.GetCurrentProcessToken().GetTokenUser()
	if err != nil {
		t.Fatal(err)
	}
	wanted := "(A;;FA;;;" + user.User.Sid.String() + ")"
	for _, path := range []string{tokenPath, credentialPath} {
		descriptor, err := windows.GetNamedSecurityInfo(path, windows.SE_FILE_OBJECT, windows.DACL_SECURITY_INFORMATION)
		if err != nil {
			t.Fatal(err)
		}
		if !strings.Contains(descriptor.String(), wanted) {
			t.Fatalf("persisted secret does not have a private DACL: %s", descriptor.String())
		}
	}
}

func TestAgentStartProcessRetainsWindowsJob(t *testing.T) {
	command := exec.Command("ping.exe", "-t", "127.0.0.1")
	streams, err := agentStartProcess(command, false, io.Discard)
	if err != nil {
		t.Fatal(err)
	}
	if streams.cleanup == nil {
		_ = command.Process.Kill()
		_ = command.Wait()
		t.Fatal("direct process did not retain a Windows Job Object")
	}
	_ = streams.input.Close()
	_ = command.Process.Kill()
	_ = command.Wait()
	if err := streams.cleanup(); err != nil {
		t.Fatal(err)
	}
}
