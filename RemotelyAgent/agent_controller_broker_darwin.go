package main

import (
    "errors"
    "os"
    "regexp"
    "strconv"
    "strings"
)

func controllerDarwinDomain() string { return "user/"+strconv.Itoa(os.Getuid()) }
func controllerDarwinJob(root string) string { return controllerDarwinDomain()+"/"+controllerStartupName(root) }

func controllerDarwinState(root string) (int64,string,error) {
    return controllerDarwinJobState(controllerDarwinJob(root))
}

func controllerDarwinJobState(job string) (int64,string,error) {
    raw, err := runControllerHostCommand("/bin/launchctl","print",job)
    if err != nil { return 0,"",err }
    text := string(raw)
    pid := int64(0)
    if match := regexp.MustCompile(`(?m)^\s*pid = ([0-9]+)\s*$`).FindStringSubmatch(text); len(match) == 2 {
        pid, err = strconv.ParseInt(match[1],10,64)
        if err != nil { return 0,"",err }
    }
    match := regexp.MustCompile(`(?m)^\s*path = (.+)\s*$`).FindStringSubmatch(text)
    if len(match) != 2 { return 0,"",errors.New("Controller Launchd Job Path Is Unconfirmed") }
    return pid,strings.TrimSpace(match[1]),nil
}

func preflightControllerHostBroker(string) error { return nil }

func startControllerHostBroker(root string,selected *controllerSelection,java string,arguments []string,directory string) error {
    if _, err := runControllerHostCommand("/bin/launchctl","print",controllerDarwinDomain()); err != nil { return controllerUnavailable("DARWIN_USER_DOMAIN","A Persistent Launchd User Domain Is Required For This SSH User") }
    previous, err := readControllerStartupReceipt(root)
    if err != nil { return err }
    if pid,path,err := controllerDarwinState(root); err == nil {
        expected := ""
        if previous != nil { expected = previous.LoadedTarget; if expected == "" { expected = previous.Target } }
        if previous == nil || previous.Kind != "launch-agent" || path != expected { return errors.New("Existing Launchd Job Is Not Owned By This Controller") }
        if pid != 0 { return errors.New("Previous Controller Broker Must Become Quiescent Before Launch") }
        if previous.CommandSHA256 == controllerCommandIdentity(java,arguments,directory) {
            current, err := readControllerBytes(previous.Target,65536)
            if err != nil || controllerBytesDigest(current) != previous.SHA256 { return errors.New("Controller Launchd Definition Changed") }
            if _, err := runControllerHostCommand("/bin/launchctl","enable",controllerDarwinJob(root)); err != nil { return controllerBrokerFailure(err) }
            if _, err := runControllerHostCommand("/bin/launchctl","kickstart",controllerDarwinJob(root)); err != nil { return controllerBrokerFailure(err) }
            return nil
        }
        if err := retireControllerBrokerJob(root,previous,func() error {
            if _, err := runControllerHostCommand("/bin/launchctl","disable",controllerDarwinJob(root)); err != nil { return err }
            observed,loaded,err := controllerDarwinState(root)
            if err != nil || observed != 0 || loaded != expected { return errors.New("Controller Launchd Retirement Is Unconfirmed") }
            _, err = runControllerHostCommand("/bin/launchctl","bootout",controllerDarwinJob(root))
            return err
        }); err != nil { return controllerBrokerFailure(err) }
    }
    if err := registerControllerStartup(root,selected,java,arguments,directory,false); err != nil { return err }
    receipt, err := readControllerStartupReceipt(root)
    if err != nil { return err }
    receipt.LoadedTarget = receipt.Target
    if err := writeControllerJSON(root,"startup.json",receipt); err != nil { return err }
    if _, err := runControllerHostCommand("/bin/launchctl","enable",controllerDarwinJob(root)); err != nil { return controllerBrokerFailure(err) }
    if _, err := runControllerHostCommand("/bin/launchctl","bootstrap",controllerDarwinDomain(),receipt.Target); err != nil { return controllerUnavailable("DARWIN_USER_SERVICE","Launchd Could Not Start This User Controller") }
    return nil
}

func verifyControllerHostBroker(root string,receipt *controllerStartupReceipt,discovery *controllerDiscovery) error {
    if receipt.Kind != "launch-agent" { return errors.New("Controller Broker Platform Changed") }
    current, err := readControllerBytes(receipt.Target,65536)
    if err != nil || controllerBytesDigest(current) != receipt.SHA256 { return errors.New("Controller Launchd Definition Changed") }
    pid,path,err := controllerDarwinState(root)
    if err != nil { return controllerUnavailable("DARWIN_USER_SERVICE","Controller Launchd State Could Not Be Verified") }
    expected := receipt.LoadedTarget
    if expected == "" { expected = receipt.Target }
    if pid != discovery.PID || path != expected { return errors.New("Controller Is Not The Verified Launchd User Process") }
    return nil
}

func controllerHostEnvironment(executable string) ([]string,error) {
    home, err := controllerAccountHome()
    if err != nil { return nil,err }
    return []string{"LANG=C","LC_ALL=C","HOME="+home,"PATH=/usr/bin:/bin"},nil
}
