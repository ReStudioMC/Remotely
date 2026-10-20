//go:build linux || darwin || windows

package main

import (
    "errors"
    "fmt"
    "path/filepath"
)

type controllerHostUnavailable struct { Capability string; Detail string }

func (failure *controllerHostUnavailable) Error() string { return failure.Detail }

func controllerUnavailable(capability,detail string) error {
    return &controllerHostUnavailable{Capability:capability,Detail:detail}
}

func requireControllerBrokerReceipt(root string,selected *controllerSelection) (*controllerStartupReceipt,error) {
    receipt, err := readControllerStartupReceipt(root)
    if err != nil { return nil,err }
    if receipt == nil || receipt.ManifestSHA256 != selected.ManifestSHA256 || receipt.ServiceID != "" && receipt.ServiceID != selected.ServiceID {
        return nil,errors.New("Controller Broker Ownership Requires Recovery")
    }
    return receipt,nil
}

func confirmControllerBroker(root string,selected *controllerSelection,discovery *controllerDiscovery) (string,error) {
    if discovery.ServiceID != selected.ServiceID || discovery.Build != selected.BuildID || discovery.LaunchID != selected.LaunchID { return "",errors.New("Controller Broker Service Identity Changed") }
    receipt, err := requireControllerBrokerReceipt(root,selected)
    if err != nil { return "",err }
    if err := verifyControllerHostBroker(root,receipt,discovery); err != nil { return "",err }
    info, err := inspectControllerOwner(discovery)
    if err != nil { return "",err }
    if info.ServiceID != selected.ServiceID || info.Epoch != discovery.Epoch { return "",errors.New("Controller Changed During Broker Verification") }
    if receipt.ServiceID == "" {
        receipt.ServiceID = selected.ServiceID
        if err := writeControllerJSON(root,"startup.json",receipt); err != nil { return "",err }
    }
    return receipt.Kind,nil
}

func controllerBrokerFailure(cause error) error {
    var unavailable *controllerHostUnavailable
    if errors.As(cause,&unavailable) { return cause }
    return fmt.Errorf("Controller Broker Requires Owner Recovery: %w",cause)
}

func controllerBrokerLog(runtimeDir string) string { return filepath.Join(runtimeDir,"controller-launch.log") }

func retireControllerBrokerJob(root string,receipt *controllerStartupReceipt,action func() error) error {
	runtimeDir, err := controllerRuntimeDirectory(root)
	if err != nil { return err }
	unlock, err := controllerFileLock(filepath.Join(runtimeDir,"service.lock"))
	if err != nil { return err }
	defer unlock()
	manifest, _, err := readControllerManifest(filepath.Join(root,"releases",receipt.ManifestSHA256,"manifest.json"),receipt.ManifestSHA256)
	if err != nil { return err }
	old := &controllerSelection{ServiceID:receipt.ServiceID,ManifestSHA256:receipt.ManifestSHA256,BuildID:manifest.BuildID,ReleaseID:manifest.ReleaseID}
	if receipt.ServiceID == "" && receipt.Policy == "ON_DEMAND" {
		stamp, err := controllerRetirementStamp(runtimeDir)
		if err != nil || stamp != "ABSENT" { return errors.New("Unenrolled Controller Activation Requires Recovery") }
		if err := controllerEmptyRuntime(runtimeDir); err != nil { return err }
	} else if err := requireControllerRetirement(runtimeDir,old,""); err != nil { return err }
	return action()
}
