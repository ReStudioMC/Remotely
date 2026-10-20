//go:build linux || darwin || windows

package main

import (
    "encoding/json"
    "errors"
    "os"
    "path/filepath"
)

func validateControllerOriginalObservation(record *controllerLegacyInspection) error {
    if record.SchemaVersion != 1 || record.MinimumProtocol != 6 || !controllerActivationPattern.MatchString(record.OperationID) || !controllerDigest(record.ManifestSHA256) || !controllerDigest(record.DiscoverySHA256) || !controllerToken(record.BuildID) || !controllerActivationPattern.MatchString(record.Epoch) || record.LockIdentity == "" { return errors.New("Original Controller Observation Is Invalid") }
    if record.Kind == "SOURCE_PROTOCOL6" && record.Protocol == 6 && record.Modern == nil { return nil }
    if record.Kind != "SOURCE_PROTOCOL7" || record.Protocol != 7 || record.Modern == nil { return errors.New("Original Controller Protocol Is Not Source Qualified") }
    active := record.Modern
    if !controllerRetirementChecksum(active) || active.State != "ACTIVE" || active.SchemaVersion != 2 || !controllerActivationPattern.MatchString(active.ActivationID) || active.ServiceID == "" || active.Epoch != record.Epoch || active.BuildID != record.BuildID || active.OperationID != "" || active.PendingEffects != 0 || !active.RecoveryRequired { return errors.New("Original Modern Activation Does Not Match Its Authenticated Owner") }
    return nil
}

func controllerModernRegistry(runtimeDir,serviceID string) error {
    state := filepath.Join(runtimeDir,"controller-state")
    if err := controllerPrivateRoot(state); err != nil { return err }
    path := filepath.Join(state,"registry.json")
    if err := controllerSecretPath(path); err != nil { return err }
    raw, err := readControllerBytes(path,16777216)
    if err != nil { return err }
    var document struct {
        Version int `json:"version"`
        ServiceID string `json:"serviceId"`
        Namespace json.RawMessage `json:"namespace"`
        Revision json.RawMessage `json:"revision"`
        Workspaces json.RawMessage `json:"workspaces"`
        Receipts json.RawMessage `json:"receipts"`
        Jobs json.RawMessage `json:"jobs"`
        StorageRoots json.RawMessage `json:"storageRoots"`
        PrivateRoots json.RawMessage `json:"privateRoots"`
    }
    if err := decodeControllerRecord(raw,&document,[]string{"version","serviceId","namespace","revision","workspaces","receipts","jobs","storageRoots","privateRoots"}); err != nil { return err }
    if document.Version != 2 || document.ServiceID == "" || document.ServiceID != serviceID { return errors.New("Original Modern Registry Identity Changed") }
    return nil
}

func verifyControllerOriginalOwner(root string,account *controllerAccountIdentity,layout *controllerAccountLayout,discovery *controllerLegacyDiscovery,features controllerLegacyFeatures) (*controllerRetirement,error) {
    if discovery.Protocol == 6 {
        if err := controllerLegacyRuntime(layout.RuntimePath); err != nil { return nil,err }
        if err := verifyControllerLegacyFeatures(features); err != nil { return nil,err }
        if err := controllerOriginalBrokers(account); err != nil { return nil,err }
        return nil,nil
    }
    if discovery.Protocol != 7 || !features.OK || features.Error != "" || features.Protocol != 7 || features.MinimumProtocol != 6 || !features.UpgradeDrain || features.BuildID != discovery.BuildID || features.ActiveProcesses < 0 { return nil,errors.New("Original Modern Controller Is Not Source-Qualified Protocol7 Minimum6") }
    modern := &controllerDiscovery{LaunchID:discovery.LaunchID,PID:discovery.PID,Port:discovery.Port,StreamPort:discovery.StreamPort,Token:discovery.Token,ServiceID:discovery.ServiceID,Epoch:discovery.Epoch,Build:discovery.BuildID,Protocol:7}
    info, err := inspectControllerOwner(modern)
    if err != nil { return nil,err }
    if info.MinimumProtocolVersion != 6 { return nil,errors.New("Original Modern Protocol Boundary Changed") }
    if err := controllerModernRegistry(layout.RuntimePath,discovery.ServiceID); err != nil { return nil,err }
    active,_,err := readControllerRetirement(layout.RuntimePath)
    if err != nil { return nil,err }
    if active == nil || active.State != "ACTIVE" || active.ServiceID != discovery.ServiceID || active.Epoch != discovery.Epoch || active.BuildID != discovery.BuildID || active.OperationID != "" { return nil,errors.New("Original Modern Active Identity Requires Recovery") }
    selected, err := readControllerSelection(root)
    if err != nil { return nil,err }
    if selected == nil {
        if err := controllerOriginalBrokers(account); err != nil { return nil,err }
    } else {
        if selected.BuildID != discovery.BuildID || selected.ServiceID != discovery.ServiceID || selected.ReleaseID != active.ReleaseID || selected.ManifestSHA256 != active.ManifestSHA256 { return nil,errors.New("Original Selected Modern Release Changed") }
        if _,err := confirmControllerBroker(root,selected,modern); err != nil { return nil,err }
    }
    return active,nil
}

func sameControllerModernActivation(expected,current *controllerRetirement) bool {
    if expected == nil || current == nil { return expected == nil && current == nil }
    return *expected == *current
}

func verifyControllerModernSettlement(approved *controllerLegacyInspection,settled *controllerRetirement) error {
    active := approved.Modern
    if active == nil || settled == nil || !controllerRetirementChecksum(settled) || settled.State != "SETTLED" && settled.State != "PARKED" || settled.SchemaVersion != 2 || settled.ActivationID != active.ActivationID || settled.ServiceID != active.ServiceID || settled.Epoch != approved.Epoch || settled.BuildID != approved.BuildID || settled.ReleaseID != active.ReleaseID || settled.ManifestSHA256 != active.ManifestSHA256 { return errors.New("Original Modern Owner Has No Matching Retirement Receipt") }
    operation, _, err := controllerRetirementOperation(settled)
    if err != nil || operation != approved.OperationID { return errors.New("Original Modern Retirement Operation Changed") }
    if settled.State == "PARKED" { return nil }
    if settled.PendingEffects != 0 || settled.RecoveryRequired { return errors.New("Original Modern Owner Has No Matching Genuine Settled Receipt") }
    return nil
}

func archiveControllerOriginalRetirement(root string) error {
    prior, err := readControllerLegacyRetirement(root)
    if err != nil || prior == nil { return err }
    if prior.State == "PREPARED" { return nil }
    if prior.State != "TERMINAL" { return errors.New("Pending Original Retirement Remains With Its Original Owner") }
    raw, err := readControllerBytes(filepath.Join(root,"legacy-retirement.json"),65536)
    if err != nil { return err }
    history := filepath.Join(root,"retirement-history")
    if err := controllerPrivateDirectory(history); err != nil { return err }
    path := filepath.Join(history,prior.Original.OperationID+".json")
    if existing,err := readControllerBytes(path,65536); err == nil {
        if controllerBytesDigest(existing) != controllerBytesDigest(raw) { return errors.New("Original Retirement History Changed") }
        return nil
    } else if !errors.Is(err,os.ErrNotExist) { return err }
    if err := writeControllerFile(path,raw,0600); err != nil { return err }
    return syncControllerDirectory(history)
}
