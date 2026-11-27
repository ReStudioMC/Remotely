package main

import (
    "errors"
    "fmt"
    "os"
    "strconv"
    "strings"
    "path/filepath"

    "golang.org/x/sys/unix"
)

func controllerLinuxLifetime() error {
	uid := strconv.Itoa(os.Getuid())
	value, err := runControllerHostCommand("/usr/bin/loginctl", "show-user", uid, "--property=Linger", "--value")
	if err == nil {
		switch strings.TrimSpace(string(value)) {
		case "yes":
			return nil
		case "no":
			return controllerUnavailable("LINUX_USER_LIFETIME", "Enable User Lingering To Keep The Controller Running After Logout. On The SSH Host, Run sudo loginctl enable-linger "+uid)
		}
	}
	return controllerUnavailable("LINUX_USER_LOGIND", "Systemd Logind Could Not Verify User Lingering For SSH Account UID "+uid)
}

func preflightControllerHostBroker(home string) error {
	if err := controllerLinuxLifetime(); err != nil {
		return err
	}
	environment, err := controllerHostEnvironment("/usr/bin/systemctl")
	if err != nil {
		return err
	}
	if _, err := runControllerHostWithEnvironment("/usr/bin/systemctl", environment, "--user", "show", "--property=Version"); err != nil {
		return controllerUnavailable("LINUX_USER_SERVICE", "Systemd User Manager Could Not Be Queried. "+err.Error())
	}
	if home == "" {
		home, err = controllerAccountHome()
		if err != nil {
			return err
		}
	}
	if err := controllerStartupDirectory(controllerSystemdDirectory(home), false); err != nil {
		return controllerUnavailable("LINUX_USER_SERVICE_DIRECTORY", err.Error())
	}
	return nil
}

func controllerLinuxUnit(root string) (map[string]string,error) {
    raw, err := runControllerHostCommand("/usr/bin/systemctl","--user","show",controllerStartupName(root)+".service","--property=LoadState,ActiveState,SubState,MainPID,FragmentPath")
    if err != nil { return nil,err }
    result := make(map[string]string)
    for _, line := range strings.Split(strings.TrimSpace(string(raw)),"\n") {
        key,value,found := strings.Cut(line,"=")
        if !found { return nil,errors.New("Controller User Unit Could Not Be Verified") }
        result[key] = value
    }
    return result,nil
}

func startControllerHostBroker(root string,selected *controllerSelection,java string,arguments []string,directory string) error {
    if err := controllerLinuxLifetime(); err != nil { return err }
    previous, err := readControllerStartupReceipt(root)
    if err != nil { return err }
    unit, probeErr := controllerLinuxUnit(root)
    if probeErr == nil && unit["LoadState"] != "not-found" {
        if previous == nil || previous.Kind != "systemd-user" || unit["FragmentPath"] != previous.Target { return errors.New("Existing User Unit Is Not Owned By This Controller") }
        pid, err := strconv.ParseInt(unit["MainPID"],10,64)
        if err != nil || pid != 0 || unit["ActiveState"] == "active" || unit["ActiveState"] == "activating" || unit["ActiveState"] == "deactivating" { return errors.New("Previous Controller Broker Must Become Quiescent Before Launch") }
    }
    if err := registerControllerStartup(root,selected,java,arguments,directory,false); err != nil {
        return fmt.Errorf("Could Not Register The Controller User Service: %w", err)
    }
    if _, err := runControllerHostCommand("/usr/bin/systemctl","--user","start",controllerStartupName(root)+".service"); err != nil { return controllerBrokerFailure(err) }
    return nil
}

func verifyControllerHostBroker(root string,receipt *controllerStartupReceipt,discovery *controllerDiscovery) error {
    if err := controllerLinuxLifetime(); err != nil { return err }
    if receipt.Kind != "systemd-user" { return errors.New("Controller Broker Platform Changed") }
    current, err := readControllerBytes(receipt.Target,65536)
    if err != nil || controllerBytesDigest(current) != receipt.SHA256 { return errors.New("Controller User Unit Definition Changed") }
    unit, err := controllerLinuxUnit(root)
    if err != nil { return controllerUnavailable("LINUX_USER_SERVICE","Controller User Service State Could Not Be Verified") }
    pid, err := strconv.ParseInt(unit["MainPID"],10,64)
    if err != nil || pid != discovery.PID || unit["ActiveState"] != "active" || unit["SubState"] != "running" || unit["FragmentPath"] != receipt.Target { return errors.New("Controller Is Not The Verified User Service Process") }
    return nil
}

func controllerHostEnvironment(executable string) ([]string,error) {
    home, err := controllerAccountHome()
    if err != nil { return nil,err }
    environment := []string{"LANG=C","LC_ALL=C","HOME="+home,"PATH=/usr/bin:/bin"}
    if filepath.Base(executable) != "systemctl" { return environment,nil }
    directory := filepath.Join("/run/user",strconv.Itoa(os.Geteuid()))
    if err := controllerPrivateRoot(directory); err != nil { return nil,controllerUnavailable("LINUX_USER_BUS","The Actual Account Runtime Directory Must Be Private And Available") }
    path := filepath.Join(directory,"bus")
    var information unix.Stat_t
    if err := unix.Lstat(path,&information); err != nil || uint32(information.Mode)&unix.S_IFMT != unix.S_IFSOCK || information.Uid != uint32(os.Geteuid()) { return nil,controllerUnavailable("LINUX_USER_BUS","The Actual Account Systemd User Bus Must Be Available") }
    descriptor, err := unix.Socket(unix.AF_UNIX,unix.SOCK_STREAM|unix.SOCK_CLOEXEC|unix.SOCK_NONBLOCK,0)
    if err != nil { return nil,err }
    defer unix.Close(descriptor)
    if err := unix.Connect(descriptor,&unix.SockaddrUnix{Name:path}); err != nil { return nil,controllerUnavailable("LINUX_USER_BUS","The Actual Account User Bus Cannot Be Connected Without Blocking") }
    peer, err := unix.GetsockoptUcred(descriptor,unix.SOL_SOCKET,unix.SO_PEERCRED)
    if err != nil || peer.Uid != uint32(os.Geteuid()) { return nil,errors.New("Controller User Bus Peer Account Is Unconfirmed") }
    return append(environment,"XDG_RUNTIME_DIR="+directory,"DBUS_SESSION_BUS_ADDRESS=unix:path="+path),nil
}
