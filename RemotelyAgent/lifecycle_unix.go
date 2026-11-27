//go:build linux || darwin || freebsd

package main

import (
	"bufio"
	"crypto/sha1"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"time"

	"github.com/creack/pty"
)

type lifecyclePaths struct {
	RunDir        string
	SocketDir     string
	SocketPath    string
	LogPath       string
	StatusPath    string
	SupervisorPid string
	ServerPid     string
	ExitCode      string
}

type lifecycleStatus struct {
	Status        string `json:"status"`
	Running       bool   `json:"running"`
	SupervisorPid string `json:"supervisorPid"`
	ServerPid     string `json:"serverPid"`
	ExitCode      string `json:"exitCode"`
	SocketPath    string `json:"socketPath"`
}

func lifecycleStart(dir string, command string) error {
	paths, err := lifecycleResolvePaths(dir)
	if err != nil {
		return err
	}
	if lifecycleSocketReady(paths.SocketPath, 300*time.Millisecond) {
		fmt.Println("RUNNING")
		return nil
	}
	_ = os.Remove(paths.SocketPath)
	if err := os.MkdirAll(paths.RunDir, 0755); err != nil {
		return err
	}
	if err := os.MkdirAll(paths.SocketDir, 0700); err != nil {
		return err
	}
	_ = os.Remove(paths.ExitCode)
	_ = os.WriteFile(paths.LogPath, nil, 0644)
	_ = os.WriteFile(paths.StatusPath, []byte("starting"), 0644)

	exe, err := os.Executable()
	if err != nil {
		return err
	}
	cmd := exec.Command(exe, deviceSupervisorCommand, "--dir", dir, "--command", command)
	cmd.Stdout = nil
	cmd.Stderr = nil
	cmd.Stdin = nil
	cmd.SysProcAttr = &syscall.SysProcAttr{Setsid: true}
	if err := cmd.Start(); err != nil {
		return err
	}
	_ = os.WriteFile(paths.SupervisorPid, []byte(strconv.Itoa(cmd.Process.Pid)), 0644)
	_ = cmd.Process.Release()

	deadline := time.Now().Add(10 * time.Second)
	for time.Now().Before(deadline) {
		if lifecycleSocketReady(paths.SocketPath, 200*time.Millisecond) {
			fmt.Println("STARTED")
			return nil
		}
		if code := readTrim(paths.ExitCode); code != "" {
			_ = os.WriteFile(paths.StatusPath, []byte("crashed"), 0644)
			return fmt.Errorf("START_FAILED exit=%s", code)
		}
		time.Sleep(100 * time.Millisecond)
	}
	_ = os.WriteFile(paths.StatusPath, []byte("crashed"), 0644)
	return errors.New("START_FAILED socket timeout")
}

func lifecycleStop(dir string, timeout time.Duration) error {
	paths, err := lifecycleResolvePaths(dir)
	if err != nil {
		return err
	}
	if !lifecycleSocketReady(paths.SocketPath, 300*time.Millisecond) {
		fmt.Println("STOPPED")
		return nil
	}
	_, _ = lifecycleControl(paths.SocketPath, "STOP\n", 2*time.Second)
	deadline := time.Now().Add(timeout)
	for time.Now().Before(deadline) {
		if !lifecycleSocketReady(paths.SocketPath, 200*time.Millisecond) {
			fmt.Println("STOPPED")
			return nil
		}
		time.Sleep(time.Second)
	}
	killPidFile(paths.ServerPid)
	killPidFile(paths.SupervisorPid)
	fmt.Println("KILLED")
	return nil
}

func lifecycleSend(dir string, command string) error {
	paths, err := lifecycleResolvePaths(dir)
	if err != nil {
		return err
	}
	payload := base64.StdEncoding.EncodeToString([]byte(command))
	out, err := lifecycleControl(paths.SocketPath, "SEND "+payload+"\n", 3*time.Second)
	if err != nil {
		return err
	}
	fmt.Println(strings.TrimSpace(out))
	return nil
}

func lifecycleReadStatus(dir string) lifecycleStatus {
	paths, err := lifecycleResolvePaths(dir)
	if err != nil {
		return lifecycleStatus{Status: "stopped", Running: false}
	}
	running := lifecycleSocketReady(paths.SocketPath, 100*time.Millisecond)
	status := readTrim(paths.StatusPath)
	if status == "" {
		status = "stopped"
	}
	if !running && (status == "starting" || status == "running" || status == "stopping") {
		status = "stopped"
	}
	return lifecycleStatus{
		Status:        status,
		Running:       running,
		SupervisorPid: readTrim(paths.SupervisorPid),
		ServerPid:     readTrim(paths.ServerPid),
		ExitCode:      readTrim(paths.ExitCode),
		SocketPath:    paths.SocketPath,
	}
}

func lifecycleSupervise(dir string, command string) int {
	paths, err := lifecycleResolvePaths(dir)
	if err != nil {
		return 2
	}
	_ = os.MkdirAll(paths.RunDir, 0755)
	_ = os.MkdirAll(paths.SocketDir, 0700)
	_ = os.Remove(paths.SocketPath)
	logFile, err := os.OpenFile(paths.LogPath, os.O_CREATE|os.O_WRONLY|os.O_APPEND, 0644)
	if err != nil {
		return 1
	}
	defer logFile.Close()

	cmd := exec.Command("bash", "-lc", command)
	cmd.Dir = dir
	ptmx, err := pty.StartWithSize(cmd, &pty.Winsize{Rows: 24, Cols: 80})
	if err != nil {
		_, _ = fmt.Fprintf(logFile, "failed to start: %v\n", err)
		return 1
	}
	defer ptmx.Close()
	_ = os.WriteFile(paths.ServerPid, []byte(strconv.Itoa(cmd.Process.Pid)), 0644)
	_ = os.WriteFile(paths.StatusPath, []byte("running"), 0644)

	listener, err := net.Listen("unix", paths.SocketPath)
	if err != nil {
		_, _ = fmt.Fprintf(logFile, "failed to listen: %v\n", err)
		_ = cmd.Process.Kill()
		return 1
	}
	defer listener.Close()
	_ = os.Chmod(paths.SocketPath, 0600)

	go func() {
		buf := make([]byte, 8192)
		for {
			n, readErr := ptmx.Read(buf)
			if n > 0 {
				_, _ = logFile.Write(buf[:n])
			}
			if readErr != nil {
				return
			}
		}
	}()
	go func() {
		for {
			conn, acceptErr := listener.Accept()
			if acceptErr != nil {
				return
			}
			go lifecycleHandleClient(conn, ptmx, paths)
		}
	}()

	waitErr := cmd.Wait()
	exitCode := 0
	if waitErr != nil {
		if exitErr, ok := waitErr.(*exec.ExitError); ok {
			exitCode = exitErr.ExitCode()
		} else {
			exitCode = 1
		}
	}
	_ = os.Remove(paths.SocketPath)
	_ = os.WriteFile(paths.ExitCode, []byte(strconv.Itoa(exitCode)), 0644)
	if exitCode == 0 {
		_ = os.WriteFile(paths.StatusPath, []byte("stopped"), 0644)
	} else {
		_ = os.WriteFile(paths.StatusPath, []byte("crashed"), 0644)
	}
	return exitCode
}

func lifecycleHandleClient(conn net.Conn, ptmx *os.File, paths lifecyclePaths) {
	defer conn.Close()
	reader := bufio.NewReader(conn)
	line, err := reader.ReadString('\n')
	if err != nil {
		return
	}
	line = strings.TrimSpace(line)
	switch {
	case strings.HasPrefix(line, "SEND "):
		payload, err := base64.StdEncoding.DecodeString(strings.TrimPrefix(line, "SEND "))
		if err == nil {
			_, err = ptmx.Write(append(payload, '\n'))
		}
		if err != nil {
			_, _ = conn.Write([]byte("ERR\n"))
		} else {
			_, _ = conn.Write([]byte("OK\n"))
		}
	case line == "STOP":
		_ = os.WriteFile(paths.StatusPath, []byte("stopping"), 0644)
		_, err := ptmx.Write([]byte(lifecycleStopInput))
		if err != nil {
			_, _ = conn.Write([]byte("ERR\n"))
		} else {
			_, _ = conn.Write([]byte("OK\n"))
		}
	default:
		_, _ = conn.Write([]byte("ERR\n"))
	}
}

func lifecycleControl(sock string, command string, timeout time.Duration) (string, error) {
	conn, err := net.DialTimeout("unix", sock, timeout)
	if err != nil {
		return "", err
	}
	defer conn.Close()
	_ = conn.SetDeadline(time.Now().Add(timeout))
	if _, err := conn.Write([]byte(command)); err != nil {
		return "", err
	}
	data, err := io.ReadAll(conn)
	if err != nil {
		return "", err
	}
	return string(data), nil
}

func lifecycleSocketReady(sock string, timeout time.Duration) bool {
	conn, err := net.DialTimeout("unix", sock, timeout)
	if err != nil {
		return false
	}
	_ = conn.Close()
	return true
}

func lifecycleResolvePaths(dir string) (lifecyclePaths, error) {
	abs, err := filepath.Abs(dir)
	if err != nil {
		return lifecyclePaths{}, err
	}
	runDir := filepath.Join(abs, ".remotely", "run")
	home, err := os.UserHomeDir()
	if err != nil || home == "" {
		home = os.TempDir()
	}
	sum := sha1.Sum([]byte(abs))
	socketDir := filepath.Join(home, ".remotely", "run", "sockets")
	socketPath := filepath.Join(socketDir, hex.EncodeToString(sum[:])[:24]+".sock")
	return lifecyclePaths{
		RunDir:        runDir,
		SocketDir:     socketDir,
		SocketPath:    socketPath,
		LogPath:       filepath.Join(runDir, "console.log"),
		StatusPath:    filepath.Join(runDir, "status"),
		SupervisorPid: filepath.Join(runDir, "supervisor.pid"),
		ServerPid:     filepath.Join(runDir, "server.pid"),
		ExitCode:      filepath.Join(runDir, "exit.code"),
	}, nil
}

func readTrim(path string) string {
	data, err := os.ReadFile(path)
	if err != nil {
		return ""
	}
	return strings.TrimSpace(string(data))
}

func killPidFile(path string) {
	pid, err := strconv.Atoi(readTrim(path))
	if err != nil || pid <= 0 {
		return
	}
	_ = syscall.Kill(-pid, syscall.SIGTERM)
	_ = syscall.Kill(pid, syscall.SIGTERM)
	time.Sleep(2 * time.Second)
	_ = syscall.Kill(-pid, syscall.SIGKILL)
	_ = syscall.Kill(pid, syscall.SIGKILL)
}
