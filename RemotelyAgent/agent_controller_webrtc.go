package main

import (
	"encoding/binary"
	"errors"
	"io"
	"os"
	"sync"
	"time"

	"github.com/pion/stun/v4"
	"github.com/pion/webrtc/v4"
)

const rtcPacketLimit = 16 * 1024
const rtcDescriptionLimit = 24 * 1024
const rtcProtocol = "restudio-link-v1"
const rtcSTUNServer = "stun:stun.l.google.com:19302"

func controllerPeer(args []string) error {
	if len(args) != 1 || (args[0] != "offer" && args[0] != "answer") {
		return errors.New("Invalid WebRTC Peer Role")
	}
	offerer := args[0] == "offer"
	var settings webrtc.SettingEngine
	settings.SetIncludeLoopbackCandidate(true)
	settings.SetSCTPMaxMessageSize(rtcPacketLimit)
	settings.SetSCTPMaxReceiveBufferSize(1024 * 1024)
	settings.SetSTUNGatherTimeout(1500 * time.Millisecond)
	server := os.Getenv("RESTUDIO_RECOLLAB_STUN")
	if server == "" {
		server = rtcSTUNServer
	}
	var configuration webrtc.Configuration
	if uri, err := stun.ParseURI(server); err == nil && uri.Scheme == stun.SchemeTypeSTUN {
		configuration.ICEServers = []webrtc.ICEServer{{URLs: []string{server}}}
	}
	pc, err := webrtc.NewAPI(webrtc.WithSettingEngine(settings)).NewPeerConnection(configuration)
	if err != nil {
		return err
	}
	defer pc.Close()
	var output sync.Mutex
	write := func(kind byte, data []byte) error {
		output.Lock()
		defer output.Unlock()
		header := [5]byte{kind}
		binary.BigEndian.PutUint32(header[1:], uint32(len(data)))
		if _, err := os.Stdout.Write(header[:]); err != nil {
			return err
		}
		if len(data) != 0 {
			_, err := os.Stdout.Write(data)
			return err
		}
		return nil
	}
	var channelMu sync.Mutex
	var channel *webrtc.DataChannel
	done := make(chan struct{})
	var once sync.Once
	end := func() { once.Do(func() { close(done); _ = write('X', nil); _ = os.Stdin.Close() }) }
	bind := func(dc *webrtc.DataChannel) {
		channelMu.Lock()
		if channel != nil || dc.Label() != rtcProtocol || dc.Protocol() != rtcProtocol || !dc.Ordered() || dc.MaxRetransmits() != nil || dc.MaxPacketLifeTime() != nil {
			channelMu.Unlock()
			end()
			return
		}
		channel = dc
		channelMu.Unlock()
		dc.OnOpen(func() {
			if write('R', nil) != nil {
				end()
			}
		})
		dc.OnMessage(func(msg webrtc.DataChannelMessage) {
			if msg.IsString || len(msg.Data) == 0 || len(msg.Data) > rtcPacketLimit || write('D', msg.Data) != nil {
				end()
			}
		})
		dc.OnError(func(error) { end() })
		dc.OnClose(end)
	}
	pc.OnDataChannel(bind)
	pc.OnConnectionStateChange(func(state webrtc.PeerConnectionState) {
		if state == webrtc.PeerConnectionStateFailed || state == webrtc.PeerConnectionStateClosed {
			end()
		}
	})
	local := func(desc webrtc.SessionDescription) error {
		gathered := webrtc.GatheringCompletePromise(pc)
		if err := pc.SetLocalDescription(desc); err != nil {
			return err
		}
		timer := time.NewTimer(3 * time.Second)
		defer timer.Stop()
		select {
		case <-gathered:
		case <-done:
			return io.EOF
		case <-timer.C:
		}
		result := pc.LocalDescription()
		if result == nil || len(result.SDP) == 0 || len(result.SDP) > rtcDescriptionLimit {
			return errors.New("Invalid Local Description")
		}
		return write('S', []byte(result.SDP))
	}
	if offerer {
		protocol := rtcProtocol
		dc, err := pc.CreateDataChannel(protocol, &webrtc.DataChannelInit{Protocol: &protocol})
		if err != nil {
			return err
		}
		bind(dc)
		offer, err := pc.CreateOffer(nil)
		if err != nil {
			return err
		}
		if err = local(offer); err != nil {
			return err
		}
	}
	remoteSet := false
	for {
		header := [5]byte{}
		if _, err = io.ReadFull(os.Stdin, header[:]); err != nil {
			return err
		}
		n := binary.BigEndian.Uint32(header[1:])
		if n == 0 || (header[0] == 'S' && (remoteSet || n > rtcDescriptionLimit)) || (header[0] == 'D' && n > rtcPacketLimit) || header[0] != 'S' && header[0] != 'D' {
			return errors.New("Invalid Peer Frame")
		}
		data := make([]byte, n)
		if _, err = io.ReadFull(os.Stdin, data); err != nil {
			return err
		}
		if header[0] == 'S' {
			remoteSet = true
			kind := webrtc.SDPTypeOffer
			if offerer {
				kind = webrtc.SDPTypeAnswer
			}
			if err = pc.SetRemoteDescription(webrtc.SessionDescription{Type: kind, SDP: string(data)}); err != nil {
				return err
			}
			if !offerer {
				answer, err := pc.CreateAnswer(nil)
				if err != nil {
					return err
				}
				if err = local(answer); err != nil {
					return err
				}
			}
		} else {
			channelMu.Lock()
			dc := channel
			channelMu.Unlock()
			if dc == nil || dc.ReadyState() != webrtc.DataChannelStateOpen || dc.BufferedAmount() > 1024*1024 {
				return errors.New("Peer Channel Is Busy")
			}
			if err = dc.Send(data); err != nil {
				return err
			}
			if err = write('K', nil); err != nil {
				return err
			}
		}
	}
}
