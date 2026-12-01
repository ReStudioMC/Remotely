//go:build linux || darwin || windows

package main

import (
	"bytes"
	"compress/gzip"
	"context"
	"testing"
)

func TestControllerDeltaRequiresExactTarget(t *testing.T) {
	var patch bytes.Buffer
	compressed := gzip.NewWriter(&patch)
	instructions := []byte("RSCDJAR1\x00\x00\x00\x02\x00\x00\x00\x00\x03\x00\x00\x00\x01\x01\x00\x00\x00\x03new")
	if _, err := compressed.Write(instructions); err != nil {
		t.Fatal(err)
	}
	if err := compressed.Close(); err != nil {
		t.Fatal(err)
	}
	want := []byte("oldnew")
	target := controllerDownload{SHA256: controllerBytesDigest(want), Bytes: int64(len(want))}
	var output bytes.Buffer
	base := bytes.NewReader([]byte("-old-"))
	if err := applyControllerDelta(context.Background(), base, base.Size(), patch.Bytes(), target, &output); err != nil || !bytes.Equal(output.Bytes(), want) {
		t.Fatalf("exact controller delta = %q, %v", output.Bytes(), err)
	}
	base.Reset([]byte("-bad-"))
	output.Reset()
	if err := applyControllerDelta(context.Background(), base, base.Size(), patch.Bytes(), target, &output); err == nil {
		t.Fatal("accepted a same-size result with a different SHA-256")
	}
}
