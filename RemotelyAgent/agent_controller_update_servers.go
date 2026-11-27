//go:build linux || darwin || windows

package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"path/filepath"
	"strconv"
	"strings"
	"time"
)

const controllerUpdateExecution = "/controller/features/server-execution/"

const (
	updateServerPending        = "PENDING"
	updateServerStopRequested  = "STOP_REQUESTED"
	updateServerStopped        = "STOPPED"
	updateServerStartRequested = "START_REQUESTED"
	updateServerStarted        = "STARTED"
	updateServerSkipped        = "SKIPPED"
)

type controllerUpdateServerPlan struct {
	ServiceID string                   `json:"serviceId"`
	Epoch     string                   `json:"epoch"`
	BuildID   string                   `json:"buildId"`
	ClientID  string                   `json:"clientId"`
	Servers   []controllerUpdateServer `json:"servers"`
}

type controllerUpdateServer struct {
	Binding    controllerUpdateWorkspaceBinding `json:"binding"`
	Root       string                           `json:"root"`
	Name       string                           `json:"name"`
	Scope      controllerUpdateProcessScope     `json:"scope"`
	StopID     string                           `json:"stopId"`
	StartID    string                           `json:"startId"`
	Phase      string                           `json:"phase"`
	StartScope controllerUpdateProcessScope     `json:"startScope"`
}

type controllerUpdateWorkspaceScope struct {
	ServiceID        string `json:"serviceId"`
	Epoch            string `json:"epoch"`
	WorkspaceID      string `json:"workspaceId"`
	Revision         string `json:"revision"`
	RequestNamespace string `json:"requestNamespace"`
}

type controllerUpdateWorkspaceBinding struct {
	Scope       controllerUpdateWorkspaceScope `json:"scope"`
	Kind        string                         `json:"kind"`
	ProfileID   string                         `json:"profileId"`
	InstanceID  string                         `json:"instanceId"`
	Revision    string                         `json:"revision"`
	Association controllerUpdateAssociation    `json:"association"`
}

type controllerUpdateAssociation struct {
	State      string `json:"state"`
	Source     string `json:"source"`
	Kind       string `json:"kind"`
	ResourceID string `json:"resourceId"`
	SourceID   string `json:"sourceId"`
	OwnerID    string `json:"ownerId"`
}

type controllerUpdateWorkspace struct {
	Binding  controllerUpdateWorkspaceBinding `json:"binding"`
	Product  string                           `json:"product"`
	Name     string                           `json:"name"`
	Removing bool                             `json:"removing"`
	Features []controllerUpdateFeature        `json:"features"`
}

type controllerUpdateFeature struct {
	ID       string `json:"id"`
	Revision string `json:"revision"`
	Owner    string `json:"owner"`
	Ready    string `json:"ready"`
	Detail   string `json:"detail"`
}

type controllerUpdateProcessScope struct {
	Epoch      string `json:"epoch"`
	Generation string `json:"generation"`
}

type controllerUpdateServerStatus struct {
	State string `json:"state"`
	Ready bool   `json:"ready"`
}

type controllerUpdateServerReceipt struct {
	ID           string                        `json:"id"`
	Scope        controllerUpdateProcessScope  `json:"scope"`
	Action       string                        `json:"action"`
	State        string                        `json:"state"`
	Detail       string                        `json:"detail"`
	AppliedScope *controllerUpdateProcessScope `json:"appliedScope"`
}

type controllerUpdateServerControl struct {
	ID      string                       `json:"id"`
	Scope   controllerUpdateProcessScope `json:"scope"`
	Action  string                       `json:"action"`
	Command string                       `json:"command"`
}

type controllerUpdateServerCall struct {
	Request struct {
		Namespace string `json:"namespace"`
		ID        string `json:"id"`
	} `json:"request"`
	Binding  controllerUpdateWorkspaceBinding `json:"binding"`
	Revision string                           `json:"revision"`
	Input    any                              `json:"input"`
}

type controllerUpdateServerHTTP struct {
	owner  *controllerLegacyDiscovery
	client *http.Client
}

func newControllerUpdateServerHTTP(owner *controllerLegacyDiscovery) (*controllerUpdateServerHTTP, error) {
	if owner == nil || owner.Protocol != 7 || !controllerActivationPattern.MatchString(owner.Epoch) || owner.ServiceID == "" ||
		!controllerToken(owner.BuildID) || !controllerToken(owner.Token) || owner.Port < 1 || owner.Port > 65535 {
		return nil, errors.New("The Verified Controller Update Owner Is Invalid")
	}
	return &controllerUpdateServerHTTP{owner, &http.Client{Transport: &http.Transport{Proxy: nil},
		Timeout: 180 * time.Second, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}}, nil
}

func (remote *controllerUpdateServerHTTP) request(ctx context.Context, path string, input, output any) error {
	method := http.MethodGet
	var body []byte
	if input != nil {
		method = http.MethodPost
		var err error
		body, err = json.Marshal(input)
		if err != nil {
			return err
		}
	}
	address := "http://127.0.0.1:" + strconv.Itoa(remote.owner.Port) + path
	request, err := http.NewRequestWithContext(ctx, method, address, bytes.NewReader(body))
	if err != nil {
		return err
	}
	request.Header.Set("Authorization", "Bearer "+remote.owner.Token)
	request.Header.Set("Content-Type", "application/json")
	response, err := remote.client.Do(request)
	if err != nil {
		return errors.New("The Controller Update Request Outcome Is Unavailable")
	}
	defer response.Body.Close()
	if response.Header.Get("X-ReStudio-Controller-Id") != remote.owner.ServiceID || response.Header.Get("X-ReStudio-Controller-Epoch") != remote.owner.Epoch ||
		remote.owner.LaunchID != "" && response.Header.Get("X-ReStudio-Controller-Launch") != remote.owner.LaunchID {
		return errors.New("The Controller Update Response Owner Changed")
	}
	if response.StatusCode != http.StatusOK {
		return fmt.Errorf("The Controller Refused The Server Update Request (HTTP %d)", response.StatusCode)
	}
	const limit = 4 * 1024 * 1024
	raw, err := io.ReadAll(io.LimitReader(response.Body, limit+1))
	if err != nil || len(raw) > limit {
		return errors.New("The Controller Update Response Is Incomplete")
	}
	if err := json.Unmarshal(raw, output); err != nil {
		return errors.New("The Controller Update Response Is Invalid")
	}
	return nil
}

func (remote *controllerUpdateServerHTTP) workspaces(ctx context.Context) ([]controllerUpdateWorkspace, error) {
	var info struct {
		ServiceID string `json:"serviceId"`
		Epoch     string `json:"epoch"`
		Build     string `json:"build"`
	}
	if err := remote.request(ctx, "/controller/info", nil, &info); err != nil {
		return nil, err
	}
	if info.ServiceID != remote.owner.ServiceID || info.Epoch != remote.owner.Epoch || info.Build != remote.owner.BuildID {
		return nil, errors.New("The Controller Update Build Or Activation Changed")
	}
	return remote.workspaceCatalog(ctx)
}

func (remote *controllerUpdateServerHTTP) workspaceCatalog(ctx context.Context) ([]controllerUpdateWorkspace, error) {
	var workspaces []controllerUpdateWorkspace
	if err := remote.request(ctx, "/controller/workspaces", nil, &workspaces); err != nil {
		return nil, err
	}
	if workspaces == nil || len(workspaces) > 512 {
		return nil, errors.New("The Controller Update Workspace Catalogue Is Invalid")
	}
	return workspaces, nil
}

func controllerUpdateServerWorkspace(workspace controllerUpdateWorkspace) bool {
	binding := workspace.Binding
	return workspace.Product == "remotely" && binding.Kind == "INSTANCE" && binding.Association.Source == "SSH" && binding.Association.Kind == "SERVER"
}

func (workspace controllerUpdateWorkspace) executionFeature() (controllerUpdateFeature, error) {
	var selected controllerUpdateFeature
	for _, feature := range workspace.Features {
		if feature.ID != "server-execution" {
			continue
		}
		if selected.ID != "" {
			return selected, errors.New("The Server Execution Feature Is Ambiguous")
		}
		selected = feature
	}
	if selected.Owner != "SERVICE" || selected.Revision == "" {
		return selected, errors.New("The Server Execution Owner Is Unavailable")
	}
	return selected, nil
}

func (remote *controllerUpdateServerHTTP) execution(ctx context.Context, workspace controllerUpdateWorkspace, route string, input, output any) error {
	feature, err := workspace.executionFeature()
	if err != nil {
		return err
	}
	if feature.Ready != "READY" || workspace.Removing || workspace.Binding.Scope.Epoch != remote.owner.Epoch || workspace.Binding.Scope.ServiceID != remote.owner.ServiceID {
		return errors.New("The Server Execution Owner Is Unavailable")
	}
	call := controllerUpdateServerCall{Revision: feature.Revision}
	id, err := controllerUUID()
	if err != nil {
		return err
	}
	call.Request.ID = id
	call.Request.Namespace = workspace.Binding.Scope.RequestNamespace
	call.Binding = workspace.Binding
	call.Input = input
	return remote.request(ctx, controllerUpdateExecution+route, call, output)
}

func validControllerUpdateScope(scope controllerUpdateProcessScope, epoch string) bool {
	generation, err := strconv.ParseUint(scope.Generation, 10, 63)
	return epoch == scope.Epoch && err == nil && strconv.FormatUint(generation, 10) == scope.Generation
}

func (remote *controllerUpdateServerHTTP) process(ctx context.Context, workspace controllerUpdateWorkspace) (controllerUpdateProcessScope, controllerUpdateServerStatus, error) {
	var scope, after controllerUpdateProcessScope
	var status controllerUpdateServerStatus
	if err := remote.execution(ctx, workspace, "scope", struct{}{}, &scope); err != nil {
		return scope, status, err
	}
	if err := remote.execution(ctx, workspace, "status", struct{}{}, &status); err != nil {
		return scope, status, err
	}
	if err := remote.execution(ctx, workspace, "scope", struct{}{}, &after); err != nil {
		return scope, status, err
	}
	if !validControllerUpdateScope(scope, remote.owner.Epoch) || scope != after {
		return scope, status, errors.New("The Server Process Changed During The Controller Update")
	}
	return scope, status, nil
}

func (remote *controllerUpdateServerHTTP) root(ctx context.Context, workspace controllerUpdateWorkspace, clientID string) (string, error) {
	var local struct {
		Workspace controllerUpdateWorkspace `json:"workspace"`
		Root      string                    `json:"root"`
		ClientID  string                    `json:"clientId"`
		Profile   struct {
			ProfileID  string `json:"profileId"`
			InstanceID string `json:"instanceId"`
			Revision   string `json:"revision"`
		} `json:"profile"`
	}
	request := struct {
		Scope    controllerUpdateWorkspaceScope `json:"scope"`
		ClientID string                         `json:"clientId"`
	}{workspace.Binding.Scope, clientID}
	if err := remote.request(ctx, "/controller/local", request, &local); err != nil {
		return "", err
	}
	if local.ClientID != clientID || local.Workspace.Binding != workspace.Binding || !controllerUpdateServerWorkspace(local.Workspace) || local.Workspace.Removing ||
		local.Profile.ProfileID != workspace.Binding.ProfileID || local.Profile.InstanceID != workspace.Binding.InstanceID || local.Profile.Revision != workspace.Binding.Revision ||
		!filepath.IsAbs(local.Root) || filepath.Clean(local.Root) != local.Root || filepath.Dir(local.Root) == local.Root || strings.ContainsAny(local.Root, "\x00\r\n") {
		return "", errors.New("The Original SSH Server Owner Or Folder Changed")
	}
	return local.Root, nil
}

func collectControllerUpdateServers(ctx context.Context, discovery *controllerLegacyDiscovery, clientID string) (*controllerUpdateServerPlan, error) {
	remote, err := newControllerUpdateServerHTTP(discovery)
	if err != nil {
		return nil, err
	}
	defer remote.client.CloseIdleConnections()
	if !controllerActivationPattern.MatchString(clientID) {
		return nil, errors.New("The SSH Server Registration Owner Is Unavailable")
	}
	workspaces, err := remote.workspaces(ctx)
	if err != nil {
		return nil, err
	}
	plan := &controllerUpdateServerPlan{ServiceID: discovery.ServiceID, Epoch: discovery.Epoch, BuildID: discovery.BuildID, ClientID: clientID,
		Servers: make([]controllerUpdateServer, 0)}
	seen := make(map[string]bool)
	for _, workspace := range workspaces {
		if !controllerUpdateServerWorkspace(workspace) {
			continue
		}
		if seen[workspace.Binding.InstanceID] {
			return nil, errors.New("The SSH Server Registration Is Ambiguous")
		}
		seen[workspace.Binding.InstanceID] = true
		owned := false
		for _, feature := range workspace.Features {
			if feature.ID == "server-execution" && feature.Owner == "SERVICE" {
				owned = true
			}
			if feature.Owner == "DRAINING" || workspace.Removing {
				return nil, fmt.Errorf("Finish The Controller Transfer For Server %q Before Updating", workspace.Name)
			}
		}
		if !owned {
			continue
		}
		scope, status, err := remote.process(ctx, workspace)
		if err != nil {
			return nil, fmt.Errorf("Checking Server %q: %w", workspace.Name, err)
		}
		if status.State == "STOPPED" || status.State == "CRASHED" {
			continue
		}
		if status.State != "RUNNING" || !status.Ready || scope.Generation == "0" {
			return nil, fmt.Errorf("Wait For Server %q To Finish Its Current Action Before Updating", workspace.Name)
		}
		root, err := remote.root(ctx, workspace, clientID)
		if err != nil {
			return nil, fmt.Errorf("Verifying Server %q Before Updating: %w", workspace.Name, err)
		}
		stop, err := controllerUUID()
		if err != nil {
			return nil, err
		}
		start, err := controllerUUID()
		if err != nil {
			return nil, err
		}
		plan.Servers = append(plan.Servers, controllerUpdateServer{Binding: workspace.Binding, Root: root, Name: workspace.Name, Scope: scope,
			StopID: stop, StartID: start, Phase: updateServerPending})
	}
	return plan, nil
}

func (remote *controllerUpdateServerHTTP) validatePlan(plan *controllerUpdateServerPlan, stopping bool) error {
	if plan == nil || remote.owner.ServiceID != plan.ServiceID || !controllerActivationPattern.MatchString(plan.ClientID) ||
		!controllerActivationPattern.MatchString(plan.Epoch) || !controllerToken(plan.BuildID) || plan.Servers == nil || len(plan.Servers) > 512 ||
		(remote.owner.Epoch == plan.Epoch || stopping) && (remote.owner.Epoch != plan.Epoch || remote.owner.BuildID != plan.BuildID) {
		return errors.New("The Original Server Update Plan Changed")
	}
	seen := make(map[string]bool)
	for _, target := range plan.Servers {
		if target.Binding.Scope.Epoch != plan.Epoch || target.Binding.Scope.ServiceID != plan.ServiceID || !validControllerUpdateScope(target.Scope, plan.Epoch) ||
			target.Scope.Generation == "0" || !controllerActivationPattern.MatchString(target.StopID) || !controllerActivationPattern.MatchString(target.StartID) ||
			target.StopID == target.StartID || seen[target.Binding.Scope.WorkspaceID] || !filepath.IsAbs(target.Root) || filepath.Clean(target.Root) != target.Root {
			return errors.New("The Original Server Update Target Changed")
		}
		switch target.Phase {
		case updateServerPending, updateServerStopRequested, updateServerStopped, updateServerSkipped:
			if target.StartScope != (controllerUpdateProcessScope{}) {
				return errors.New("The Original Server Update Progress Is Invalid")
			}
		case updateServerStartRequested, updateServerStarted:
			if !controllerActivationPattern.MatchString(target.StartScope.Epoch) || !validControllerUpdateScope(target.StartScope, target.StartScope.Epoch) {
				return errors.New("The Original Server Restart Scope Is Invalid")
			}
		default:
			return errors.New("The Original Server Update Progress Is Invalid")
		}
		seen[target.Binding.Scope.WorkspaceID] = true
	}
	return nil
}

func (remote *controllerUpdateServerHTTP) registeredTarget(catalog []controllerUpdateWorkspace, target *controllerUpdateServer) (controllerUpdateWorkspace, error) {
	for _, current := range catalog {
		if current.Binding.Scope.WorkspaceID != target.Binding.Scope.WorkspaceID {
			continue
		}
		binding := current.Binding
		binding.Scope.Epoch = target.Binding.Scope.Epoch
		if !controllerUpdateServerWorkspace(current) || current.Removing || binding != target.Binding || current.Binding.Scope.Epoch != remote.owner.Epoch {
			break
		}
		return current, nil
	}
	return controllerUpdateWorkspace{}, errors.New("The Original SSH Server Registration Or Folder Changed")
}

func (remote *controllerUpdateServerHTTP) target(ctx context.Context, catalog []controllerUpdateWorkspace, target *controllerUpdateServer, clientID string) (controllerUpdateWorkspace, error) {
	current, err := remote.registeredTarget(catalog, target)
	if err != nil {
		return current, err
	}
	root, err := remote.root(ctx, current, clientID)
	if err != nil {
		return current, err
	}
	if root != target.Root {
		return current, errors.New("The Original SSH Server Folder Changed")
	}
	return current, nil
}

func (remote *controllerUpdateServerHTTP) awaitExecution(ctx context.Context, catalog *[]controllerUpdateWorkspace, target *controllerUpdateServer) error {
	for {
		current, err := remote.registeredTarget(*catalog, target)
		if err != nil {
			return err
		}
		feature, err := current.executionFeature()
		if err != nil {
			return err
		}
		switch feature.Ready {
		case "READY":
			return nil
		case "STARTING":
			if err := waitControllerUpdateServer(ctx); err != nil {
				return errors.New("The Server Execution Service Is Still Starting")
			}
		default:
			if feature.Detail != "" {
				return fmt.Errorf("The Server Execution Service Is Unavailable: %s", feature.Detail)
			}
			return errors.New("The Server Execution Service Is Unavailable")
		}
		*catalog, err = remote.workspaceCatalog(ctx)
		if err != nil {
			return err
		}
	}
}

func (remote *controllerUpdateServerHTTP) find(ctx context.Context, workspace controllerUpdateWorkspace, id string, scope controllerUpdateProcessScope) (controllerUpdateServerReceipt, error) {
	var receipt controllerUpdateServerReceipt
	err := remote.execution(ctx, workspace, "find", map[string]string{"id": id, "epoch": scope.Epoch}, &receipt)
	if err == nil && (receipt.ID != id || receipt.Scope.Epoch != scope.Epoch) {
		err = errors.New("The Original Server Update Receipt Changed")
	}
	return receipt, err
}

func (remote *controllerUpdateServerHTTP) action(ctx context.Context, workspace controllerUpdateWorkspace, id, action string,
	scope controllerUpdateProcessScope, before func() error) (controllerUpdateServerReceipt, error) {
	receipt, err := remote.find(ctx, workspace, id, scope)
	if err != nil {
		return receipt, err
	}
	if receipt.State == "UNKNOWN" {
		if err := before(); err != nil {
			return receipt, err
		}
		if err := remote.execution(ctx, workspace, "submit", controllerUpdateServerControl{ID: id, Scope: scope, Action: action}, &receipt); err != nil {
			return receipt, err
		}
	}
	for {
		if receipt.ID != id || receipt.Scope != scope || receipt.Action != action {
			return receipt, errors.New("The Original Server Update Receipt Changed")
		}
		if receipt.State == "SUCCEEDED" {
			return receipt, nil
		}
		if receipt.State != "ACCEPTED" {
			if receipt.Detail != "" {
				return receipt, errors.New(receipt.Detail)
			}
			return receipt, errors.New("The Original Server Update Request Did Not Settle")
		}
		if err := waitControllerUpdateServer(ctx); err != nil {
			return receipt, err
		}
		receipt, err = remote.find(ctx, workspace, id, scope)
		if err != nil {
			return receipt, err
		}
	}
}

func waitControllerUpdateServer(ctx context.Context) error {
	timer := time.NewTimer(500 * time.Millisecond)
	defer timer.Stop()
	select {
	case <-ctx.Done():
		return errors.New("The Original Server Update Action Is Still Settling")
	case <-timer.C:
		return nil
	}
}

func (remote *controllerUpdateServerHTTP) waitForState(ctx context.Context, workspace controllerUpdateWorkspace, expected controllerUpdateProcessScope, state string) error {
	for {
		scope, status, err := remote.process(ctx, workspace)
		if err != nil {
			return err
		}
		if scope != expected {
			return errors.New("The Server Process Generation Changed During The Controller Update")
		}
		if status.State == state && (state != "RUNNING" || status.Ready) {
			return nil
		}
		if status.State != "STARTING" && status.State != "STOPPING" && !(state == "RUNNING" && status.State == "RUNNING") {
			return errors.New("The Server Did Not Reach Its Expected State During The Controller Update")
		}
		if err := waitControllerUpdateServer(ctx); err != nil {
			return err
		}
	}
}

func stopControllerUpdateServers(ctx context.Context, discovery *controllerLegacyDiscovery, plan *controllerUpdateServerPlan, persist func() error) error {
	remote, err := newControllerUpdateServerHTTP(discovery)
	if err != nil {
		return err
	}
	defer remote.client.CloseIdleConnections()
	if err := remote.validatePlan(plan, true); err != nil {
		return err
	}
	workspaces, err := remote.workspaces(ctx)
	if err != nil {
		return err
	}
	for index := range plan.Servers {
		target := &plan.Servers[index]
		switch target.Phase {
		case updateServerStopped, updateServerSkipped:
			continue
		case updateServerPending, updateServerStopRequested:
		default:
			return errors.New("Servers Already Began Restarting For This Controller Update")
		}
		workspace, err := remote.target(ctx, workspaces, target, plan.ClientID)
		if err == nil {
			err = remote.stop(ctx, workspace, target, persist)
		}
		if err != nil {
			return fmt.Errorf("Stopping Server %q For The Update: %w", target.Name, err)
		}
	}
	return nil
}

func (remote *controllerUpdateServerHTTP) stop(ctx context.Context, workspace controllerUpdateWorkspace, target *controllerUpdateServer, persist func() error) error {
	if target.Phase == updateServerPending {
		scope, status, err := remote.process(ctx, workspace)
		if err != nil {
			return err
		}
		if status.State == "STOPPED" && scope == target.Scope {
			target.Phase = updateServerSkipped
			return persist()
		}
		if scope != target.Scope || status.State != "RUNNING" || !status.Ready {
			return errors.New("The Running Server Changed Before Its Confirmed Stop")
		}
		target.Phase = updateServerStopRequested
		if err := persist(); err != nil {
			return err
		}
	}
	receipt, err := remote.action(ctx, workspace, target.StopID, "STOP", target.Scope, func() error {
		scope, status, err := remote.process(ctx, workspace)
		if err != nil {
			return err
		}
		if scope != target.Scope || status.State != "RUNNING" || !status.Ready {
			return errors.New("The Original Server Stop Outcome Requires Recovery")
		}
		return nil
	})
	if err != nil {
		return err
	}
	if receipt.Detail == "Server Stop Was Already Complete Or Accepted" || receipt.Detail == "Automatic Server Restart Was Cancelled" {
		target.Phase = updateServerSkipped
		return persist()
	}
	if err := remote.waitForState(ctx, workspace, target.Scope, "STOPPED"); err != nil {
		return err
	}
	target.Phase = updateServerStopped
	return persist()
}

func resumeControllerUpdateServers(ctx context.Context, discovery *controllerLegacyDiscovery, plan *controllerUpdateServerPlan, persist func() error) error {
	remote, err := newControllerUpdateServerHTTP(discovery)
	if err != nil {
		return err
	}
	defer remote.client.CloseIdleConnections()
	if err := remote.validatePlan(plan, false); err != nil {
		return err
	}
	workspaces, err := remote.workspaces(ctx)
	if err != nil {
		return err
	}
	var failures []error
	for index := range plan.Servers {
		target := &plan.Servers[index]
		if target.Phase == updateServerPending || target.Phase == updateServerStarted || target.Phase == updateServerSkipped {
			continue
		}
		err := remote.awaitExecution(ctx, &workspaces, target)
		if err == nil {
			workspace, issue := remote.target(ctx, workspaces, target, plan.ClientID)
			err = issue
			if err == nil {
				err = remote.resume(ctx, workspace, target, persist)
			}
		}
		if err != nil {
			failures = append(failures, fmt.Errorf("Restarting Server %q After The Update: %w", target.Name, err))
		}
	}
	return errors.Join(failures...)
}

func (remote *controllerUpdateServerHTTP) resume(ctx context.Context, workspace controllerUpdateWorkspace, target *controllerUpdateServer, persist func() error) error {
	if target.Phase == updateServerStopRequested {
		if remote.owner.Epoch != target.Scope.Epoch {
			return errors.New("The Original Server Stop Was Not Confirmed Before Retirement")
		}
		receipt, err := remote.find(ctx, workspace, target.StopID, target.Scope)
		if err != nil {
			return err
		}
		if receipt.State != "SUCCEEDED" || receipt.Action != "STOP" || receipt.Scope != target.Scope {
			return errors.New("The Original Server Stop Outcome Requires Recovery")
		}
		if err := remote.stop(ctx, workspace, target, persist); err != nil || target.Phase == updateServerSkipped {
			return err
		}
	}
	if target.Phase == updateServerStopped {
		scope, status, err := remote.process(ctx, workspace)
		if err != nil {
			return err
		}
		original := scope == target.Scope || scope.Epoch != target.Scope.Epoch && scope.Generation == "0"
		if !original || status.State != "STOPPED" {
			return errors.New("The Stopped Server Changed Before Restart. Check Its Current State")
		}
		target.Phase = updateServerStartRequested
		target.StartScope = scope
		if err := persist(); err != nil {
			return err
		}
	}
	if target.StartScope.Epoch != remote.owner.Epoch {
		return errors.New("The Original Server Restart Owner Changed")
	}
	receipt, err := remote.action(ctx, workspace, target.StartID, "START", target.StartScope, func() error {
		scope, status, err := remote.process(ctx, workspace)
		if err != nil {
			return err
		}
		if scope != target.StartScope || status.State != "STOPPED" {
			return errors.New("The Original Server Restart Outcome Requires Recovery")
		}
		return nil
	})
	if err != nil {
		return err
	}
	if receipt.AppliedScope == nil || !validControllerUpdateScope(*receipt.AppliedScope, target.StartScope.Epoch) {
		return errors.New("The Controller Did Not Prove Which Server Process Was Restarted")
	}
	prior, _ := strconv.ParseUint(target.StartScope.Generation, 10, 63)
	generation, _ := strconv.ParseUint(receipt.AppliedScope.Generation, 10, 63)
	if generation != prior+1 {
		return errors.New("The Controller Restarted A Different Server Process Generation")
	}
	if err := remote.waitForState(ctx, workspace, *receipt.AppliedScope, "RUNNING"); err != nil {
		return err
	}
	target.Phase = updateServerStarted
	return persist()
}
