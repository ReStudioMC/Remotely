//go:build linux || windows

package main

import (
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"runtime"
	"slices"
	"strings"
)

func controllerSSHExecutionPlatform(root string) bool {
	return len(filepath.Join(root, "execution.sock")) < 108
}

func controllerSSHExecutionCommand(args []string) (bool, error) {
	if len(args) == 1 && args[0] == "--ssh-capability" {
		fmt.Println(controllerSSHExecutionVersion)
		return true, nil
	}
	if len(args) != 1 || args[0] != "--ssh" && args[0] != "--ssh-host" {
		return false, nil
	}
	return true, runControllerSSHExecution(args[0] == "--ssh-host")
}

func runControllerSSHExecution(brokered bool) error {
	account, err := controllerAccount()
	if err != nil {
		return err
	}
	root := filepath.Join(account.LocatorDirectory, "installation")
	if !controllerSSHExecutionPlatform(root) {
		return errors.New("The SSH Execution Socket Path Is Too Long")
	}
	layout, err := readControllerAccountLayout(root)
	if err != nil {
		return err
	}
	selected, err := readControllerSelection(root)
	if err != nil {
		return err
	}
	if selected == nil || selected.SchemaVersion != 1 {
		return errors.New("SSH Execution Requires A Verified Native Controller Selection")
	}
	bootstrap, err := controllerUpdateExecutable(root, selected.ManifestSHA256)
	if err != nil {
		return err
	}
	executable, err := os.Executable()
	if err != nil || executable != bootstrap {
		return errors.New("SSH Execution Must Start From Its Verified Bootstrap")
	}
	if !brokered {
		return startControllerSSHExecution(root, bootstrap)
	}
	unlock, err := controllerFileLockWait(filepath.Join(root, "execution.lock"), false)
	if err != nil {
		return err
	}
	defer unlock()
	requests := &scopedExecutionAuthority{runtime: layout.RuntimePath}
	if err := requests.pinRequests(); err != nil {
		return err
	}
	defer requests.closeRequests()
	prove := func(pid int) (*executionOwner, error) {
		return proveControllerSSHExecution(account, layout, requests, pid)
	}
	host, err := newExecutionHost(prove, nil)
	if err != nil {
		return err
	}
	host.bootstrap = strings.TrimSuffix(strings.TrimPrefix(filepath.Base(bootstrap), "bootstrap-"), executionSuffix)
	return serveExecutionHost(filepath.Join(root, "execution.sock"), host)
}

func proveControllerSSHExecution(account *controllerAccountIdentity, layout *controllerAccountLayout, requests *scopedExecutionAuthority, pid int) (*executionOwner, error) {
	root := layout.InstallPath
	selected, err := readControllerSelection(root)
	if err != nil || selected == nil || selected.SchemaVersion != 1 {
		return nil, errors.New("SSH Execution Owner Selection Is Unavailable")
	}
	discovery, err := readControllerDiscovery(layout.RuntimePath)
	if err != nil || discovery.PID != int64(pid) || discovery.LaunchID != selected.LaunchID || discovery.Build != selected.BuildID ||
		selected.ServiceID != "" && discovery.ServiceID != selected.ServiceID || selected.Epoch != "" && discovery.Epoch != selected.Epoch {
		return nil, errors.New("SSH Execution Peer Does Not Match Its Selection")
	}
	watch, err := observeControllerProcess(int64(pid))
	if err != nil {
		return nil, err
	}
	admitted := false
	defer func() {
		if !admitted {
			watch.close()
		}
	}()
	release := filepath.Join(root, "releases", selected.ManifestSHA256)
	manifest, raw, err := readControllerModernManifest(filepath.Join(release, "manifest.json"), selected.ManifestSHA256)
	if err != nil || manifest.BuildID != selected.BuildID || manifest.ReleaseID != selected.ReleaseID {
		return nil, errors.New("SSH Execution Owner Release Does Not Match Its Selection")
	}
	classpath := controllerClasspath(release, manifest)
	identity := watch.identity()
	executable := identity.Executable == selected.JavaPath || runtime.GOOS == "windows" && strings.EqualFold(identity.Executable, selected.JavaPath)
	if identity.Kind != "PROCESS_CONTROLLER" || identity.AccountID != account.ID || identity.RuntimePath != layout.RuntimePath ||
		identity.LaunchID != selected.LaunchID || !executable || !controllerSSHExecutionImage(identity) {
		return nil, errors.New("SSH Execution Peer Native Identity Does Not Match Its Selection")
	}
	arguments, err := executionControllerArgs(pid)
	option := slices.Index(arguments, "-cp")
	if err != nil || option < 0 || option+1 >= len(arguments) || arguments[option+1] != classpath ||
		!slices.Contains(arguments, "-Drestudio.controller.sshExecutionBootstrap="+controllerBootstrapPath(root, manifest)) ||
		!slices.Contains(arguments, "-Drestudio.controller.manifestSha256="+selected.ManifestSHA256) ||
		!slices.Contains(arguments, "-Drestudio.controller.selectionFile="+filepath.Join(root, "selected.json")) {
		return nil, errors.New("SSH Execution Peer Command Does Not Match Its Verified Release")
	}
	stamps := make(map[string]string)
	for _, path := range append(filepath.SplitList(classpath), selected.JavaPath) {
		stamp, err := controllerFileIdentity(path)
		if err != nil {
			return nil, err
		}
		stamps[path] = stamp
	}
	if err := verifyControllerRelease(release, manifest, raw); err != nil {
		return nil, err
	}
	if err := verifyControllerFile(selected.JavaPath, selected.JavaSHA256, selected.JavaBytes); err != nil {
		return nil, err
	}
	active, _, err := readControllerRetirement(layout.RuntimePath)
	if err != nil || active == nil || active.SchemaVersion != 2 || active.State != "ACTIVE" || active.OperationID != "" ||
		active.ServiceID != discovery.ServiceID || active.Epoch != discovery.Epoch || active.BuildID != selected.BuildID ||
		active.ReleaseID != selected.ReleaseID || active.ManifestSHA256 != selected.ManifestSHA256 {
		return nil, errors.New("SSH Execution Peer Has No Matching Active Owner")
	}
	receipt, err := requireControllerBrokerReceipt(root, selected)
	if err != nil {
		return nil, err
	}
	if err := verifyControllerHostBroker(root, receipt, discovery); err != nil {
		return nil, err
	}
	if err := requireScopedExecutionOwner(discovery); err != nil {
		return nil, err
	}
	current := func() error {
		now, err := readControllerAccountLayout(root)
		if err != nil || *now != *layout {
			return errors.New("SSH Execution Account Layout Changed")
		}
		again, err := readControllerSelection(root)
		if err != nil || !sameControllerActivationSelection(selected, again) {
			return errors.New("SSH Execution Owner Selection Changed")
		}
		if err := requests.requestsCurrent(); err != nil {
			return err
		}
		for path, expected := range stamps {
			if actual, err := controllerFileIdentity(path); err != nil || actual != expected {
				return errors.New("SSH Execution Launcher Artifact Changed")
			}
		}
		return watch.current()
	}
	if err := current(); err != nil {
		return nil, err
	}
	env, err := executionEnvironment(selected.JavaPath, layout.RuntimePath)
	if err != nil {
		return nil, err
	}
	if library := controllerJavaLibraryPath(root, selected.JavaPath); library != "" {
		env = append(env, "LD_LIBRARY_PATH="+library)
	}
	config := executionLauncherConfig{directory: layout.RuntimePath, requests: requests.requests.Name(), java: selected.JavaPath,
		classpath: classpath, env: env, current: current}
	admitted = true
	return &executionOwner{service: discovery.ServiceID, epoch: discovery.Epoch, watch: watch, start: config.start}, nil
}
