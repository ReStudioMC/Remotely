package main

import (
    "errors"
    "strings"
)

func controllerPersistentInventory(account *controllerAccountIdentity) error {
    raw, err := runControllerHostCommand("/usr/bin/systemctl","--user","list-unit-files","--type=service","--no-legend","--no-pager")
    if err != nil { return controllerUnavailable("LINUX_BROKER_INVENTORY","The Account Systemd User Unit Inventory Must Be Readable") }
    lines := strings.Split(strings.TrimSpace(string(raw)),"\n")
    if len(lines) > 8192 { return errors.New("Controller Broker Inventory Is Too Large") }
    for _,line := range lines {
        fields := strings.Fields(line)
        if len(fields) == 0 { continue }
        name := fields[0]
        if !strings.HasSuffix(name,".service") || strings.ContainsAny(name,"\x00\r\n/") { return errors.New("Controller User Unit Inventory Is Invalid") }
        definition, err := runControllerHostCommand("/usr/bin/systemctl","--user","show",name,"--property=ExecStart,FragmentPath,LoadState")
        if err != nil { return errors.New("A User Unit Cannot Be Inspected Before Controller Enrollment") }
        if strings.HasPrefix(name,"restudio-controller-") || strings.Contains(string(definition),"restudio.rebase.process.ManagedProcessController") || strings.Contains(string(definition),".remotely/controller") {
            return errors.New("An Existing Persistent Controller Broker Requires Exact Owner Retirement")
        }
    }
    return nil
}
