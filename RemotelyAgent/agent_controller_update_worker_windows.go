package main

import (
	"encoding/base64"
	"encoding/json"
	"errors"
	"strings"
	"syscall"

	"golang.org/x/sys/windows"
)

func startControllerUpdateWorker(root, executable, operation string, args []string) error {
	unlock, err := lockControllerUpdateWorkerLaunch(root, executable, operation, args)
	if err != nil {
		return err
	}
	defer unlock()
	account, err := windows.GetCurrentProcessToken().GetTokenUser()
	if err != nil {
		return err
	}
	name := controllerUpdateWorkerName(root)
	quoted := make([]string, len(args))
	for index, arg := range args {
		quoted[index] = syscall.EscapeArg(arg)
	}
	request, err := json.Marshal(map[string]string{
		"name": name, "owner": account.User.Sid.String(), "description": "Controller Update Worker " + name,
		"executable": executable, "arguments": strings.Join(quoted, " "), "directory": root,
	})
	if err != nil {
		return err
	}
	session, err := openControllerPowerShellSession()
	if err != nil {
		return err
	}
	defer session.close()
	script := `$ErrorActionPreference='Stop'
$request=[Text.Encoding]::UTF8.GetString([Convert]::FromBase64String('` + base64.StdEncoding.EncodeToString(request) + `')) | ConvertFrom-Json
$service=New-Object -ComObject 'Schedule.Service'
$service.Connect()
$folder=$service.GetFolder('\')
$task=$null
try {$task=$folder.GetTask($request.name)} catch {if($_.Exception.HResult -ne -2147024894 -and ($null -eq $_.Exception.InnerException -or $_.Exception.InnerException.HResult -ne -2147024894)) {throw}}
$register=2
if($null -ne $task) {
    $definition=$task.Definition
    $principal=[string]$definition.Principal.UserId
    if($principal.StartsWith('S-1-')) {$sid=$principal} else {$sid=(New-Object System.Security.Principal.NTAccount($principal)).Translate([System.Security.Principal.SecurityIdentifier]).Value}
    if($sid -ne $request.owner -or [int]$definition.Principal.LogonType -ne 2 -or [int]$definition.Principal.RunLevel -ne 0 -or
        $definition.RegistrationInfo.Description -cne $request.description -or $definition.Actions.Count -ne 1 -or $definition.Triggers.Count -ne 0 -or
        [int]$definition.Settings.MultipleInstances -ne 2 -or $definition.Settings.ExecutionTimeLimit -ne 'PT30M' -or
        -not $definition.Settings.AllowDemandStart -or -not $task.Enabled) {Write-Output 'UNOWNED'; return}
    $action=$definition.Actions.Item(1)
    if([int]$action.Type -ne 0) {Write-Output 'UNOWNED'; return}
    $matches=[string]::Equals($action.Path,$request.executable,[StringComparison]::OrdinalIgnoreCase) -and
        [string]::Equals($action.WorkingDirectory,$request.directory,[StringComparison]::OrdinalIgnoreCase) -and $action.Arguments -ceq $request.arguments
    $active=([int]$task.State -in @(2,4))
    if($matches -and $active) {Write-Output 'ACCEPTED'; return}
    if($active) {Write-Output 'BUSY'; return}
    $register=4
    if($matches) {$register=0}
}
if($register -ne 0) {
    $definition=$service.NewTask(0)
    $definition.RegistrationInfo.Description=$request.description
    $definition.Principal.UserId=$request.owner
    $definition.Principal.LogonType=2
    $definition.Principal.RunLevel=0
    $definition.Settings.MultipleInstances=2
    $definition.Settings.ExecutionTimeLimit='PT30M'
    $definition.Settings.AllowDemandStart=$true
    $definition.Settings.DisallowStartIfOnBatteries=$false
    $definition.Settings.StopIfGoingOnBatteries=$false
    $action=$definition.Actions.Create(0)
    $action.Path=$request.executable
    $action.Arguments=$request.arguments
    $action.WorkingDirectory=$request.directory
    $null=$folder.RegisterTaskDefinition($request.name,$definition,$register,$request.owner,$null,2,$null)
    $task=$folder.GetTask($request.name)
}
$running=$task.Run($null)
if($null -eq $running) {throw 'Controller Update Task Did Not Start'}
Write-Output 'ACCEPTED'
`
	result, err := session.query(script)
	if err != nil {
		return controllerBrokerFailure(err)
	}
	switch string(result) {
	case "ACCEPTED":
		return nil
	case "BUSY":
		return errors.New("Another Controller Update Worker Is Still Running")
	case "UNOWNED":
		return errors.New("Existing Controller Update Task Is Not Owned By This Controller")
	default:
		return errors.New("Controller Update Task Launch Result Is Invalid")
	}
}
