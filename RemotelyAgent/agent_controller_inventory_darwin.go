package main

import (
    "errors"
    "os"
    "path/filepath"
    "strings"
)

func controllerPersistentInventory(account *controllerAccountIdentity) error {
    state, err := runControllerHostCommand("/bin/launchctl","print",controllerDarwinDomain())
    if err != nil { return controllerUnavailable("DARWIN_BROKER_INVENTORY","The Actual Account Launchd User Domain Must Be Readable") }
    if strings.Contains(string(state),"restudio-controller-") || strings.Contains(string(state),"restudio.rebase.process.ManagedProcessController") { return errors.New("An Existing Launchd Controller Requires Exact Owner Retirement") }
    for _,directory := range []string{filepath.Join(account.Home,"Library","LaunchAgents"),"/Library/LaunchAgents"} {
        entries, err := os.ReadDir(directory)
        if errors.Is(err,os.ErrNotExist) { continue }
        if err != nil || len(entries) > 8192 { return errors.New("Persistent Launchd Definitions Cannot Be Inspected") }
        for _,entry := range entries {
            if !strings.HasSuffix(entry.Name(),".plist") { continue }
            path := filepath.Join(directory,entry.Name())
            if err := controllerSecurePath(path,false); err != nil { return err }
            definition, err := runControllerHostCommand("/usr/bin/plutil","-convert","xml1","-o","-","--",path)
            if err != nil { return errors.New("A Launchd Definition Cannot Be Inspected") }
            if strings.Contains(entry.Name(),"restudio-controller-") || strings.Contains(string(definition),"restudio.rebase.process.ManagedProcessController") || strings.Contains(string(definition),".remotely/controller") {
                return errors.New("An Existing Persistent Controller Broker Requires Exact Owner Retirement")
            }
        }
    }
    return nil
}
