package main

import (
    "errors"
    "strings"
)

func controllerPersistentInventory(account *controllerAccountIdentity) error {
    script := "$ErrorActionPreference='Stop'; $service=New-Object -ComObject Schedule.Service; $service.Connect(); $count=0; function InspectFolder($folder) { foreach($task in $folder.GetTasks(1)) { $script:count++; if($script:count -gt 8192) {throw 'Task Inventory Is Too Large'}; $matched=$task.Name.StartsWith('restudio-controller-'); foreach($action in $task.Definition.Actions) { if($action.Type -eq 0) {$text=[string]$action.Path+' '+[string]$action.Arguments; if($text.Contains('restudio.rebase.process.ManagedProcessController') -or $text.Contains('.remotely\\controller')) {$matched=$true}} }; if($matched) {$principal=[string]$task.Definition.Principal.UserId; if($principal.StartsWith('S-1-')) {$sid=$principal} else {$sid=(New-Object System.Security.Principal.NTAccount($principal)).Translate([System.Security.Principal.SecurityIdentifier]).Value}; if($sid -eq '"+strings.ReplaceAll(account.ID,"'","''")+"') {throw 'An Existing Persistent Controller Task Requires Exact Owner Retirement'} }; }; foreach($child in $folder.GetFolders(0)) {InspectFolder $child} }; InspectFolder ($service.GetFolder('\\')); Write-Output 'COMPLETE'"
    raw, err := controllerPowerShellQuery(script)
    if err != nil { return controllerUnavailable("WINDOWS_BROKER_INVENTORY","The Complete Account Task Scheduler Definition Inventory Must Be Readable Without Elevation") }
    if strings.TrimSpace(string(raw)) != "COMPLETE" { return errors.New("Controller Task Inventory Is Incomplete") }
    return nil
}
