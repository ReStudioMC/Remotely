//go:build linux || darwin || windows

package main

import (
    "encoding/json"
    "errors"
    "path/filepath"
    "strings"
)

type controllerProcessIdentity struct {
    Kind string `json:"kind"`
    PID int64 `json:"pid"`
    AccountID string `json:"accountId"`
    Start string `json:"start"`
    Executable string `json:"executable"`
    ExecutableIdentity string `json:"executableIdentity"`
    CommandSHA256 string `json:"commandSha256"`
    RuntimePath string `json:"runtimePath"`
    LaunchID string `json:"launchId,omitempty"`
}

type controllerProcessWatch interface {
    identity() controllerProcessIdentity
    current() error
    terminal() (bool,error)
    terminate() error
    close()
}

func controllerProcessArguments(pid int64,accountID,start,executable,executableIdentity string,arguments []string) (controllerProcessIdentity,error) {
    identity := controllerProcessIdentity{PID:pid,AccountID:accountID,Start:start,Executable:executable,ExecutableIdentity:executableIdentity}
    encoded, err := json.Marshal(arguments)
    if err != nil { return identity,err }
    identity.CommandSHA256 = controllerBytesDigest(encoded)
    for index,argument := range arguments {
        if strings.HasPrefix(argument,"-Drestudio.controller.launchId=") {
            launch := strings.TrimPrefix(argument,"-Drestudio.controller.launchId=")
            if identity.LaunchID != "" || !controllerActivationPattern.MatchString(launch) { return identity,errors.New("Controller Launch Identity Is Invalid Or Duplicated") }
            identity.LaunchID = launch
        }
        if strings.Contains(argument,"restudio.rebase.localcontrol.") || strings.Contains(argument,"LocalServerController") { identity.Kind = "UNSUPPORTED_LEGACY" }
        if argument == "restudio.rebase.process.ManagedProcessDetachedLauncherMain" { identity.Kind = "DETACHED_LAUNCHER" }
        if argument != "restudio.rebase.process.ManagedProcessControllerMain" { continue }
        if identity.Kind != "" { return identity,errors.New("Controller Process Command Has Multiple Entry Points") }
        identity.Kind = "PROCESS_CONTROLLER"
        if identity.RuntimePath != "" || index+2 != len(arguments) { return identity,errors.New("Controller Process Command Is Ambiguous") }
        selected := arguments[index+1]
        if !filepath.IsAbs(selected) || filepath.Clean(selected) != selected || strings.ContainsAny(selected,"\x00\r\n") { return identity,errors.New("Controller Process Runtime Is Not Canonical") }
        identity.RuntimePath = selected
    }
    return identity,nil
}

func sameControllerProcess(expected,current controllerProcessIdentity) bool {
    return expected == current && expected.PID > 0 && expected.AccountID != "" && expected.Start != "" && expected.ExecutableIdentity != "" && controllerDigest(expected.CommandSHA256)
}
