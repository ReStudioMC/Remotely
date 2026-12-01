//go:build linux || windows

package main

import (
	"errors"
	"net"
	"time"
)

func serveExecutionHost(path string, host *executionHost) error {
	listener, err := listenExecutionSocket(path)
	if err != nil {
		return err
	}
	defer listener.Close()
	active := make(chan struct{}, 16)
	for {
		if host.park() {
			return nil
		}
		if err := listener.SetDeadline(time.Now().Add(time.Second)); err != nil {
			return err
		}
		conn, err := listener.AcceptUnix()
		if err != nil {
			var timeout net.Error
			if !errors.As(err, &timeout) || !timeout.Timeout() {
				return err
			}
			continue
		}
		select {
		case active <- struct{}{}:
			go func() {
				defer conn.Close()
				_ = conn.SetDeadline(time.Now().Add(15 * time.Second))
				peer, err := executionPeer(conn)
				var request executionRequest
				if err != nil || readExecutionFrame(conn, &request) != nil {
					<-active
					return
				}
				if request.Action == "observe" {
					<-active
					_ = writeExecutionFrame(conn, host.handle(peer, request))
					return
				}
				defer func() { <-active }()
				reply := host.handle(peer, request)
				_ = writeExecutionFrame(conn, reply)
				if request.Action == "park-empty" && reply.Error == "" {
					host.finishParking()
				}
			}()
		default:
			conn.Close()
		}
	}
}
