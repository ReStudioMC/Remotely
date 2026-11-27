//go:build linux || darwin || windows

package main

import (
	"errors"
	"path/filepath"
	"runtime"
	"strings"
)

func lockControllerUpdateWorkerLaunch(root, executable, operation string, args []string) (func(), error) {
	if !controllerActivationPattern.MatchString(operation) || !filepath.IsAbs(root) || filepath.Clean(root) != root ||
		filepath.Dir(executable) != filepath.Join(root, "bootstrap") ||
		len(args) != 7 || args[0] != "controller-update" || args[1] != "--mode" || args[2] != "worker" ||
		args[3] != "--manifest-sha256" || !controllerDigest(args[4]) || args[5] != "--operation" || args[6] != operation {
		return nil, errors.New("Controller Update Worker Launch Identity Is Invalid")
	}
	name := filepath.Base(executable)
	suffix := ""
	if runtime.GOOS == "windows" {
		suffix = ".exe"
	}
	digest := strings.TrimSuffix(strings.TrimPrefix(name, "bootstrap-"), suffix)
	if !controllerDigest(digest) || executable != filepath.Join(root, "bootstrap", "bootstrap-"+digest+suffix) ||
		strings.ContainsAny(root, "\x00\r\n") || strings.ContainsAny(executable, "\x00\r\n") {
		return nil, errors.New("Controller Update Worker Executable Is Invalid")
	}
	if err := controllerPrivateRoot(root); err != nil {
		return nil, err
	}
	if err := controllerSecurePath(executable, false); err != nil {
		return nil, err
	}
	return controllerFileLock(filepath.Join(root, "update-worker-launch.lock"))
}

func controllerUpdateWorkerName(root string) string {
	return controllerStartupName(root) + "-update"
}
