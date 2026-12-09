//go:build linux || windows

package main

import (
	"errors"
	"log"
	"net"
	"sync"
	"time"
)

const executionRequestTimeout = 5 * time.Second
const executionReplyTimeout = 3 * time.Second

type executionTransportLog struct {
	mu   sync.Mutex
	last map[string]time.Time
}

func (l *executionTransportLog) failure(stage string, started time.Time, err error) {
	l.mu.Lock()
	defer l.mu.Unlock()
	now := time.Now()
	if now.Sub(l.last[stage]) < time.Second {
		return
	}
	l.last[stage] = now
	log.Printf("Native execution %s failed after %s: %v", stage, now.Sub(started).Round(time.Millisecond), err)
}

func serveExecutionConnection(conn *net.UnixConn, host *executionHost, active chan struct{}, diagnostic *executionTransportLog) {
	defer conn.Close()
	started := time.Now()
	admitted := true
	defer func() {
		if admitted {
			<-active
		}
	}()
	if err := conn.SetReadDeadline(started.Add(executionRequestTimeout)); err != nil {
		diagnostic.failure("read deadline", started, err)
		return
	}
	peer, err := executionPeer(conn)
	if err != nil {
		diagnostic.failure("peer proof", started, err)
		return
	}
	var request executionRequest
	if err := readExecutionFrame(conn, &request); err != nil {
		diagnostic.failure("frame read", started, err)
		return
	}
	var reply executionReply
	if request.Action == "observe" {
		if err := conn.SetDeadline(time.Time{}); err != nil {
			diagnostic.failure("observe deadline", started, err)
			return
		}
		<-active
		admitted = false
		disconnected := make(chan struct{})
		go func() {
			var extra [1]byte
			_, _ = conn.Read(extra[:])
			close(disconnected)
		}()
		reply = host.observeUntil(peer, request, disconnected)
	} else {
		reply = host.handle(peer, request)
	}
	if err := conn.SetWriteDeadline(time.Now().Add(executionReplyTimeout)); err != nil {
		diagnostic.failure("write deadline", started, err)
	} else if err := writeExecutionFrame(conn, reply); err != nil {
		diagnostic.failure("reply write", started, err)
	}
	if request.Action == "park-empty" && reply.Error == "" {
		host.finishParking()
	}
}

func serveExecutionHost(path string, host *executionHost) error {
	var listener *net.UnixListener
	defer func() {
		if listener != nil {
			_ = listener.Close()
		}
	}()
	active := make(chan struct{}, 16)
	diagnostic := &executionTransportLog{last: make(map[string]time.Time)}
	for {
		if host.park() {
			return nil
		}
		started := time.Now()
		if listener == nil {
			var err error
			listener, err = listenExecutionSocket(path)
			if err != nil {
				diagnostic.failure("listen", started, err)
				if !host.hasProcesses() {
					return err
				}
				time.Sleep(250 * time.Millisecond)
				continue
			}
		}
		if err := listener.SetDeadline(started.Add(time.Second)); err != nil {
			diagnostic.failure("accept deadline", started, err)
			if !host.hasProcesses() {
				return err
			}
			_ = listener.Close()
			listener = nil
			time.Sleep(250 * time.Millisecond)
			continue
		}
		conn, err := listener.AcceptUnix()
		if err != nil {
			var network net.Error
			if errors.As(err, &network) && network.Timeout() {
				continue
			}
			diagnostic.failure("accept", started, err)
			if network == nil || !network.Temporary() {
				if !host.hasProcesses() {
					return err
				}
				_ = listener.Close()
				listener = nil
			}
			time.Sleep(250 * time.Millisecond)
			continue
		}
		select {
		case active <- struct{}{}:
			go serveExecutionConnection(conn, host, active, diagnostic)
		default:
			diagnostic.failure("admission", started, errors.New("execution connection capacity is full"))
			conn.Close()
		}
	}
}
