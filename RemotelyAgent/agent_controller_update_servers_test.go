//go:build linux || darwin || windows

package main

import (
	"archive/zip"
	"bytes"
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strconv"
	"strings"
	"testing"
	"time"
)

func TestControllerUpdateRejectsMismatchedPackagedBuild(t *testing.T) {
	manifest := &controllerManifest{BuildID: "candidate", ProtocolVersion: 7, MinimumProtocolVersion: 6}
	manifest.Closure.SHA256 = strings.Repeat("a", 64)
	var output bytes.Buffer
	archive := zip.NewWriter(&output)
	entry, err := archive.Create("META-INF/restudio/controller-build.properties")
	if err != nil {
		t.Fatal(err)
	}
	metadata := "buildId=candidate\nclosureSha256=" + manifest.Closure.SHA256 + "\nprotocolVersion=7\nminimumProtocolVersion=6\n"
	if _, err := entry.Write([]byte(metadata)); err != nil {
		t.Fatal(err)
	}
	if err := archive.Close(); err != nil {
		t.Fatal(err)
	}
	packaged, err := zip.NewReader(bytes.NewReader(output.Bytes()), int64(output.Len()))
	if err != nil {
		t.Fatal(err)
	}
	if err := verifyControllerUpdateBuild(packaged.File[0], manifest); err != nil {
		t.Fatalf("rejected matching package metadata: %v", err)
	}
	manifest.BuildID = "other-candidate"
	if err := verifyControllerUpdateBuild(packaged.File[0], manifest); err == nil {
		t.Fatal("accepted a package that identifies itself as a different controller build")
	}
}

func TestControllerUpdateWaitsForRegisteredExecutionOwner(t *testing.T) {
	const service = "test-service"
	const oldEpoch = "a2799f71-805a-4a1a-8e88-6204d912db3c"
	const newEpoch = "6b24c339-7ef9-49c0-91bd-689db424931b"
	const token = "fixture-authority"
	current := controllerUpdateWorkspace{Product: "remotely"}
	current.Binding.Kind = "INSTANCE"
	current.Binding.Scope = controllerUpdateWorkspaceScope{ServiceID: service, Epoch: newEpoch, WorkspaceID: "remotely:fixture"}
	current.Binding.Association = controllerUpdateAssociation{Source: "SSH", Kind: "SERVER"}
	current.Features = []controllerUpdateFeature{{ID: "server-execution", Revision: "8", Owner: "SERVICE", Ready: "STARTING"}}
	target := controllerUpdateServer{Binding: current.Binding}
	target.Binding.Scope.Epoch = oldEpoch
	ready := current
	ready.Features = []controllerUpdateFeature{{ID: "server-execution", Revision: "8", Owner: "SERVICE", Ready: "READY"}}

	controller := httptest.NewServer(http.HandlerFunc(func(response http.ResponseWriter, request *http.Request) {
		if request.Method != http.MethodGet || request.URL.Path != "/controller/workspaces" || request.Header.Get("Authorization") != "Bearer "+token {
			response.WriteHeader(http.StatusForbidden)
			return
		}
		response.Header().Set("X-ReStudio-Controller-Id", service)
		response.Header().Set("X-ReStudio-Controller-Epoch", newEpoch)
		_ = json.NewEncoder(response).Encode([]controllerUpdateWorkspace{ready})
	}))
	defer controller.Close()
	port, err := strconv.Atoi(strings.TrimPrefix(controller.URL, "http://127.0.0.1:"))
	if err != nil {
		t.Fatal(err)
	}
	remote, err := newControllerUpdateServerHTTP(&controllerLegacyDiscovery{Port: port, Token: token, Epoch: newEpoch, ServiceID: service, BuildID: "fixture", Protocol: 7})
	if err != nil {
		t.Fatal(err)
	}
	defer remote.client.CloseIdleConnections()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	catalog := []controllerUpdateWorkspace{current}
	if err := remote.awaitExecution(ctx, &catalog, &target); err != nil {
		t.Fatal(err)
	}
	if catalog[0].Features[0].Ready != "READY" {
		t.Fatal("update did not refresh the registered execution owner")
	}
	recovering := catalog[0]
	recovering.Features = []controllerUpdateFeature{{ID: "server-execution", Revision: "8", Owner: "SERVICE", Ready: "RECOVERY", Detail: "Original Session Needs Recovery"}}
	catalog[0] = recovering
	if err := remote.awaitExecution(ctx, &catalog, &target); err == nil || !strings.Contains(err.Error(), "Original Session Needs Recovery") {
		t.Fatalf("recovery state was not surfaced: %v", err)
	}
}
