//go:build linux || windows

package main

import (
	"errors"
	"os/exec"
	"path/filepath"
	"strings"
)

const guardedWorkloadEnv = "RESTUDIO_GUARDED_WORKLOAD_"

type executionLauncherConfig struct {
	directory string
	requests  string
	java      string
	classpath string
	env       []string
	current   func() error
}

func (config executionLauncherConfig) start(request executionRequest) (*executionProcess, error) {
	spec := request.Start
	if !validExecutionSize(request.Rows, request.Columns) || !filepath.IsAbs(spec.Directory) || filepath.Clean(spec.Directory) != spec.Directory ||
		strings.ContainsAny(spec.Directory, "\x00\r\n") || spec.Witness == "" || len(spec.Witness) > 1024 || strings.ContainsAny(spec.Witness, "\x00\r\n") ||
		len(spec.Command) < 1 || len(spec.Command) > 4096 || spec.Command[0] == "" {
		return nil, errors.New("Guarded Execution Start Is Invalid")
	}
	for _, argument := range spec.Command {
		if strings.ContainsRune(argument, 0) {
			return nil, errors.New("Guarded Execution Argument Is Invalid")
		}
	}
	env := append(append([]string(nil), config.env...), "LANG=C.UTF-8", "LC_ALL=C.UTF-8", "TERM=xterm-256color")
	options := make(map[string]bool)
	for name, value := range spec.Env {
		upper := strings.ToUpper(name)
		if name == "" || strings.HasPrefix(upper, "LD_") || strings.HasPrefix(upper, guardedWorkloadEnv) || upper == "LC_ALL" ||
			strings.ContainsAny(name, "=\x00") || strings.ContainsRune(value, 0) {
			return nil, errors.New("Guarded Execution Environment Is Invalid")
		}
		switch upper {
		case "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS":
			if options[upper] {
				return nil, errors.New("Guarded Execution Environment Is Invalid")
			}
			options[upper] = true
			name = guardedWorkloadEnv + upper
		}
		env = append(env, name+"="+value)
	}
	ready := filepath.Join(config.requests, request.OperationID+".cwd")
	release := filepath.Join(config.requests, request.OperationID+".release")
	if err := config.current(); err != nil {
		return nil, err
	}
	guard, err := newExecutionGuard(config.requests, request.OperationID)
	if err != nil {
		return nil, err
	}
	if err := config.current(); err != nil {
		return nil, err
	}
	arguments := []string{"-Xms16m", "-XX:+UseSerialGC", "-XX:CICompilerCount=2", "-Dfile.encoding=UTF-8", "-Djava.io.tmpdir=" + config.requests,
		"-Drestudio.managed.workloadJavaOptions=true", "-cp", config.classpath, executionLauncher,
		"--restudio-native-working-directory", spec.Directory, spec.Witness, ready, release}
	command := exec.Command(config.java, append(arguments, spec.Command...)...)
	command.Dir, command.Env = config.directory, env
	return config.startExecutionPTY(command, request, ready, release, guard)
}
