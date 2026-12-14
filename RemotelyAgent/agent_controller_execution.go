//go:build linux || windows

package main

import (
	"bytes"
	"encoding/binary"
	"encoding/json"
	"errors"
	"io"
	"strings"
	"sync"
	"sync/atomic"
	"time"
	"unicode"
)

const executionFrameLimit = 512 << 10
const executionReplayLimit = 256 << 10
const executionSpoolLimit = 256 << 10
const executionProcessLimit = 32
const executionIdle = 30 * time.Second
const executionObserve = 10 * time.Second
const executionProvisional = "PROVISIONAL"
const executionReleased = "RELEASED"
const executionTerminal = "TERMINAL"
const executionRejectedLimit = 256

type executionFailure struct{ code, detail string }

func (failure executionFailure) Error() string { return failure.detail }

var (
	executionGenerationUnavailable = executionFailure{"GENERATION_UNAVAILABLE", "Original Execution Generation Is Unavailable"}
	executionInvalidAction         = executionFailure{"INVALID_ACTION", "Execution Action Is Invalid"}
	executionHostClosing           = executionFailure{"HOST_CLOSING", "Execution Host Is Closing"}
	executionObserverBusy          = executionFailure{"OBSERVER_BUSY", "Execution Observer Is Already Waiting"}
)

type executionRequest struct {
	Action      string         `json:"action"`
	Host        string         `json:"host,omitempty"`
	Grant       string         `json:"grant,omitempty"`
	ProcessID   string         `json:"processId,omitempty"`
	Generation  uint64         `json:"generation,omitempty"`
	OperationID string         `json:"operationId,omitempty"`
	Sequence    uint64         `json:"sequence,omitempty"`
	After       uint64         `json:"after,omitempty"`
	Limit       int            `json:"limit,omitempty"`
	Input       []byte         `json:"input,omitempty"`
	Rows        uint16         `json:"rows,omitempty"`
	Columns     uint16         `json:"columns,omitempty"`
	Start       *executionSpec `json:"start,omitempty"`
}

type executionSpec struct {
	Directory string            `json:"directory"`
	Witness   string            `json:"witness"`
	Command   []string          `json:"command"`
	Env       map[string]string `json:"env,omitempty"`
}

type executionStatus struct {
	ProcessID     string `json:"processId"`
	Generation    uint64 `json:"generation"`
	OperationID   string `json:"operationId"`
	PID           int    `json:"pid"`
	Start         string `json:"start"`
	Session       int    `json:"session"`
	Ready         string `json:"ready"`
	Release       string `json:"release"`
	Phase         string `json:"phase"`
	Released      bool   `json:"released,omitempty"`
	StopRequested bool   `json:"stopRequested,omitempty"`
	Exit          *int   `json:"exit,omitempty"`
	NextInput     uint64 `json:"nextInput"`
}

type executionReply struct {
	Host             string            `json:"host"`
	Grant            string            `json:"grant,omitempty"`
	Bootstrap        string            `json:"bootstrap,omitempty"`
	Error            string            `json:"error,omitempty"`
	ErrorCode        string            `json:"errorCode,omitempty"`
	Rejected         bool              `json:"rejected,omitempty"`
	Process          *executionStatus  `json:"process,omitempty"`
	Processes        []executionStatus `json:"processes,omitempty"`
	GenerationFloors map[string]uint64 `json:"generationFloors,omitempty"`
	First            uint64            `json:"first,omitempty"`
	Next             uint64            `json:"next,omitempty"`
	Cursor           uint64            `json:"cursor,omitempty"`
	Gap              bool              `json:"gap,omitempty"`
	Data             []byte            `json:"data,omitempty"`
	MaxReplayBytes   int               `json:"maxReplayBytes,omitempty"`
	KeepAlive        bool              `json:"keepAlive,omitempty"`
	Revision         uint64            `json:"revision"`
}

func (reply executionReply) failed(err error) executionReply {
	reply.Error = err.Error()
	reply.ErrorCode = "OTHER"
	if failure, ok := err.(executionFailure); ok {
		reply.ErrorCode = failure.code
	}
	return reply
}

type executionRejection struct {
	ProcessID   string
	Generation  uint64
	OperationID string
	Reason      string
}

type executionOwner struct {
	service string
	epoch   string
	watch   controllerProcessWatch
	scoped  *scopedExecutionGrant
	start   func(executionRequest) (*executionProcess, error)
}

func (owner *executionOwner) close() {
	owner.watch.close()
	if owner.scoped != nil {
		_ = owner.scoped.lock.Close()
	}
}

type executionProcess struct {
	mu         sync.Mutex
	status     executionStatus
	startHash  string
	buffer     []byte
	next       uint64
	lastInput  string
	inputHash  string
	inputError string
	write      func([]byte) error
	resize     func(uint16, uint16) error
	release    func() (bool, error)
	terminate  func()
	forget     func() error
	changed    func()
}

type executionHost struct {
	mu         sync.Mutex
	grantMu    sync.Mutex
	id         string
	bootstrap  string
	service    string
	owner      *executionOwner
	grant      string
	process        map[string]*executionProcess
	forgot         map[string]executionStatus
	rejectedFloors map[string]uint64
	rejected       map[string]executionRejection
	rejectedOrder  []string
	prove      func(int) (*executionOwner, error)
	start      func(executionRequest) (*executionProcess, error)
	emptySince time.Time
	closing    bool
	parking    bool
	revision   atomic.Uint64
	changes    chan struct{}
	observing  bool
}

func newExecutionHost(prove func(int) (*executionOwner, error), start func(executionRequest) (*executionProcess, error)) (*executionHost, error) {
	id, err := controllerUUID()
	if err != nil {
		return nil, err
	}
	return &executionHost{id: id, prove: prove, start: start, process: make(map[string]*executionProcess),
		forgot: make(map[string]executionStatus), rejectedFloors: make(map[string]uint64), rejected: make(map[string]executionRejection), changes: make(chan struct{}, 1), emptySince: time.Now()}, nil
}

func (host *executionHost) handle(pid int, request executionRequest) (reply executionReply) {
	if request.Action == "grant" {
		grant, floors, processes, err := host.admit(pid)
		reply := executionReply{Host: host.id, Grant: grant, Bootstrap: host.bootstrap, Processes: processes, GenerationFloors: floors,
			MaxReplayBytes: executionReplayLimit, KeepAlive: true, Revision: host.revision.Load()}
		if err != nil {
			return reply.failed(err)
		}
		return reply
	}
	if request.Action == "observe" {
		return host.observe(pid, request)
	}
	host.mu.Lock()
	defer host.mu.Unlock()
	reply = executionReply{Host: host.id, Revision: host.revision.Load()}
	fail := func(err string) executionReply {
		return reply.failed(errors.New(err))
	}
	if err := host.requireGrant(pid, request); err != nil {
		return reply.failed(err)
	}
	if request.Action != "status" && request.Action != "read" && request.Action != "list" {
		if err := host.owner.watch.current(); err != nil {
			return fail("Execution Grant Owner Identity Changed")
		}
	}
	if request.Action == "list" {
		for _, process := range host.process {
			process.mu.Lock()
			reply.Processes = append(reply.Processes, process.status)
			process.mu.Unlock()
		}
		reply.GenerationFloors = host.generationFloors()
		return reply
	}
	if request.Action == "park-empty" {
		if len(host.process) != 0 {
			return fail("Execution Host Still Owns Processes")
		}
		host.parking = true
		return reply
	}
	if !validExecutionProcessID(request.ProcessID) || request.Generation == 0 {
		return fail("Execution Process Identity Is Invalid")
	}
	process := host.process[request.ProcessID]
	previous := host.forgot[request.ProcessID]
	if request.Action == "forget" && previous.Exit != nil && previous.Generation == request.Generation && previous.OperationID == request.OperationID {
		reply.Process = &previous
		return reply
	}
	if request.Action == "reject-absent" {
		if !controllerActivationPattern.MatchString(request.OperationID) {
			return fail("Original Execution Start Is Not Admitted")
		}
		if process != nil && process.status.Generation == request.Generation {
			process.mu.Lock()
			status := process.status
			process.mu.Unlock()
			if status.OperationID != request.OperationID {
				return fail("Original Execution Start Identity Changed")
			}
			reply.Process = &status
			reply.Revision = host.revision.Load()
			return reply
		}
		if rejected, ok := host.rejected[request.OperationID]; ok {
			if rejected.ProcessID != request.ProcessID || rejected.Generation != request.Generation {
				return fail("Original Execution Start Is Already Used")
			}
			reply.Rejected = true
			return reply
		}
		for _, original := range host.forgot {
			if original.OperationID == request.OperationID {
				return reply.failed(executionGenerationUnavailable)
			}
		}
		host.recordRejection(request, "Original Execution Generation Was Never Admitted")
		reply.Rejected = true
		return reply
	}
	rejectStart := func(reason string) executionReply {
		host.recordRejection(request, reason)
		reply.Rejected = true
		return fail(reason)
	}
	startHash := ""
	if request.Action == "start" {
		if request.Start == nil || !controllerActivationPattern.MatchString(request.OperationID) {
			return rejectStart("Original Execution Start Is Not Admitted")
		}
		if rejected, ok := host.rejected[request.OperationID]; ok {
			reply.Rejected = true
			if rejected.ProcessID == request.ProcessID && rejected.Generation == request.Generation {
				return fail(rejected.Reason)
			}
			return fail("Original Execution Start Is Already Used")
		}
		encoded, err := json.Marshal([]any{request.Start, request.Rows, request.Columns})
		if err != nil {
			return rejectStart("Original Execution Start Cannot Be Identified")
		}
		startHash = controllerBytesDigest(encoded)
	}
	if request.Action == "start" && process == nil {
		floor := previous.Generation
		if rejectedFloor := host.rejectedFloors[request.ProcessID]; rejectedFloor > floor {
			floor = rejectedFloor
		}
		if request.Generation <= floor {
			return rejectStart("Original Execution Start Is Not Admitted")
		}
		if len(host.process) >= executionProcessLimit || len(host.forgot) >= executionProcessLimit && previous.Generation == 0 {
			return rejectStart("Execution Host Capacity Is Full")
		}
		for _, original := range host.forgot {
			if original.OperationID == request.OperationID {
				return rejectStart("Original Execution Start Is Already Used")
			}
		}
		var err error
		start := host.start
		if host.owner.start != nil {
			start = host.owner.start
		}
		process, err = start(request)
		if err != nil {
			return rejectStart(err.Error())
		}
		host.process[request.ProcessID] = process
		process.mu.Lock()
		process.startHash = startHash
		process.changed = host.changed
		host.forgot[request.ProcessID] = executionStatus{Generation: request.Generation, OperationID: request.OperationID}
		process.mu.Unlock()
		host.changed()
		if host.owner.scoped != nil {
			if err := host.owner.scoped.current(pid); err != nil {
				return fail(err.Error())
			}
		}
	}
	if process == nil || process.status.Generation != request.Generation {
		if request.Action == "start" {
			return rejectStart(executionGenerationUnavailable.Error())
		}
		if request.Action == "status" {
			if rejected, ok := host.rejected[request.OperationID]; ok && rejected.ProcessID == request.ProcessID && rejected.Generation == request.Generation {
				reply.Rejected = true
				return fail(rejected.Reason)
			}
		}
		return reply.failed(executionGenerationUnavailable)
	}
	process.mu.Lock()
	defer process.mu.Unlock()
	switch request.Action {
	case "start":
		if process.status.OperationID != request.OperationID || process.startHash != startHash {
			return fail("Original Execution Start Identity Changed")
		}
	case "status":
	case "release", "cancel", "terminate":
		if process.status.OperationID != request.OperationID {
			return fail("Original Execution Start Identity Changed")
		}
		if err := process.control(request.Action); err != nil {
			return fail(err.Error())
		}
	case "read":
		if request.Limit < 1 || request.Limit > executionReplayLimit || request.After > process.next {
			return fail("Execution Output Range Is Invalid")
		}
		reply.First, reply.Next, reply.Cursor, reply.Data = process.read(request.After, request.Limit)
		reply.Gap = reply.First > request.After
	case "input":
		if err := process.input(request); err != nil {
			return fail(err.Error())
		}
	case "resize":
		if process.status.Phase != executionReleased || !validExecutionSize(request.Rows, request.Columns) {
			return fail("Execution Terminal Size Is Invalid Or Process Is Terminal")
		}
		if err := process.resize(request.Rows, request.Columns); err != nil {
			return fail("Execution Terminal Resize Failed")
		}
	case "forget":
		if process.status.Exit == nil || process.status.OperationID != request.OperationID {
			return fail("Original Execution Generation Is Not Settled")
		}
		if err := process.forget(); err != nil {
			return fail(err.Error())
		}
		if process.status.Generation >= host.forgot[request.ProcessID].Generation {
			host.forgot[request.ProcessID] = process.status
		}
		delete(host.process, request.ProcessID)
		host.changed()
		if len(host.process) == 0 {
			host.emptySince = time.Now()
		}
	default:
		return reply.failed(executionInvalidAction)
	}
	status := process.status
	reply.Process = &status
	reply.Revision = host.revision.Load()
	return reply
}

func (host *executionHost) requireGrant(pid int, request executionRequest) error {
	if host.closing || host.parking {
		return executionHostClosing
	}
	if host.owner == nil || request.Host != host.id || request.Grant != host.grant || host.owner.watch.identity().PID != int64(pid) {
		return errors.New("Execution Grant Is Not Current")
	}
	if ended, err := host.owner.watch.terminal(); err != nil || ended {
		return errors.New("Execution Grant Owner Is Not Live")
	}
	if host.owner.scoped != nil {
		if request.Action == "status" || request.Action == "read" || request.Action == "list" {
			return host.owner.scoped.currentRead(pid)
		}
		return host.owner.scoped.current(pid)
	}
	return nil
}

func (host *executionHost) changed() {
	host.revision.Add(1)
	select {
	case host.changes <- struct{}{}:
	default:
	}
}

func (host *executionHost) observe(pid int, request executionRequest) executionReply {
	return host.observeUntil(pid, request, nil)
}

func (host *executionHost) observeUntil(pid int, request executionRequest, disconnected <-chan struct{}) executionReply {
	host.mu.Lock()
	reply := executionReply{Host: host.id, Revision: host.revision.Load()}
	if err := host.requireGrant(pid, request); err != nil {
		reply = reply.failed(err)
	} else if request.After > reply.Revision {
		reply = reply.failed(errors.New("Execution Revision Is Invalid"))
	} else if request.After == reply.Revision && host.observing {
		reply = reply.failed(executionObserverBusy)
	} else if request.After == reply.Revision {
		host.observing = true
		host.mu.Unlock()
		timer := time.NewTimer(executionObserve)
		defer timer.Stop()
		for request.After == host.revision.Load() {
			select {
			case <-host.changes:
				continue
			case <-timer.C:
			case <-disconnected:
			}
			break
		}
		host.mu.Lock()
		host.observing = false
		reply.Revision = host.revision.Load()
		if err := host.requireGrant(pid, request); err != nil {
			reply = reply.failed(err)
		}
	}
	host.mu.Unlock()
	return reply
}

func (process *executionProcess) control(action string) error {
	switch action {
	case "release":
		if process.status.Phase != executionProvisional || process.status.StopRequested {
			return nil
		}
		released, err := process.release()
		if err != nil || !released {
			return err
		}
		process.status.Phase = executionReleased
		process.status.Released = true
	case "cancel":
		if process.status.Phase == executionReleased {
			return errors.New("Released Execution Cannot Be Cancelled")
		}
		fallthrough
	case "terminate":
		if process.status.Phase == executionTerminal || process.status.StopRequested {
			return nil
		}
		process.status.StopRequested = true
		process.terminate()
	}
	process.changed()
	return nil
}

func (host *executionHost) generationFloors() map[string]uint64 {
	if len(host.forgot) == 0 && len(host.process) == 0 && len(host.rejectedFloors) == 0 {
		return nil
	}
	floors := make(map[string]uint64, len(host.forgot)+len(host.process)+len(host.rejectedFloors))
	for id, previous := range host.forgot {
		if previous.Generation > floors[id] {
			floors[id] = previous.Generation
		}
	}
	for id, floor := range host.rejectedFloors {
		if floor > floors[id] {
			floors[id] = floor
		}
	}
	for id, active := range host.process {
		active.mu.Lock()
		generation := active.status.Generation
		active.mu.Unlock()
		if generation > floors[id] {
			floors[id] = generation
		}
	}
	if len(floors) == 0 {
		return nil
	}
	return floors
}

func (host *executionHost) recordRejection(request executionRequest, reason string) {
	if validExecutionProcessID(request.ProcessID) && request.Generation > 0 {
		previous := host.forgot[request.ProcessID]
		admittedSlot := previous.Generation > 0 || host.process[request.ProcessID] != nil ||
			host.rejectedFloors[request.ProcessID] > 0 || len(host.forgot) < executionProcessLimit && len(host.rejectedFloors) < executionProcessLimit
		if admittedSlot {
			if host.rejectedFloors == nil {
				host.rejectedFloors = make(map[string]uint64)
			}
			if request.Generation > host.rejectedFloors[request.ProcessID] {
				host.rejectedFloors[request.ProcessID] = request.Generation
			}
			if host.process[request.ProcessID] == nil && request.Generation > previous.Generation &&
				(previous.Generation > 0 || len(host.forgot) < executionProcessLimit) {
				host.forgot[request.ProcessID] = executionStatus{Generation: request.Generation}
			}
		}
	}
	if !controllerActivationPattern.MatchString(request.OperationID) {
		return
	}
	if host.rejected == nil {
		host.rejected = make(map[string]executionRejection)
	}
	if _, exists := host.rejected[request.OperationID]; exists {
		return
	}
	if len(host.rejectedOrder) >= executionRejectedLimit {
		delete(host.rejected, host.rejectedOrder[0])
		host.rejectedOrder = host.rejectedOrder[1:]
	}
	host.rejected[request.OperationID] = executionRejection{
		ProcessID:   request.ProcessID,
		Generation:  request.Generation,
		OperationID: request.OperationID,
		Reason:      reason,
	}
	host.rejectedOrder = append(host.rejectedOrder, request.OperationID)
}

func (host *executionHost) snapshotProcesses() []executionStatus {
	if len(host.process) == 0 {
		return nil
	}
	statuses := make([]executionStatus, 0, len(host.process))
	for _, process := range host.process {
		process.mu.Lock()
		statuses = append(statuses, process.status)
		process.mu.Unlock()
	}
	return statuses
}

func (host *executionHost) admit(pid int) (string, map[string]uint64, []executionStatus, error) {
	if !host.grantMu.TryLock() {
		return "", nil, nil, errors.New("Execution Grant Verification Is Pending")
	}
	defer host.grantMu.Unlock()
	claimed, err := host.prove(pid)
	if err != nil {
		return "", nil, nil, err
	}
	defer func() {
		if claimed != nil {
			claimed.close()
		}
	}()
	host.mu.Lock()
	defer host.mu.Unlock()
	if host.closing || host.parking {
		return "", nil, nil, executionHostClosing
	}
	if err := claimed.watch.current(); err != nil {
		return "", nil, nil, err
	}
	if host.service != "" && host.service != claimed.service {
		return "", nil, nil, errors.New("Execution Service Identity Changed")
	}
	if host.owner != nil {
		if host.owner.epoch == claimed.epoch && sameControllerProcess(host.owner.watch.identity(), claimed.watch.identity()) {
			if host.owner.scoped != nil {
				if err := host.owner.scoped.current(pid); err != nil {
					return "", nil, nil, err
				}
			}
			if host.bootstrap != "" && len(host.process) == 0 {
				host.emptySince = time.Now()
			}
			return host.grant, host.generationFloors(), host.snapshotProcesses(), nil
		}
		ended, err := host.owner.watch.terminal()
		if err != nil || !ended || host.owner.epoch == claimed.epoch {
			return "", nil, nil, errors.New("Original Execution Grant Is Still Owned")
		}
		if host.owner.scoped != nil || claimed.scoped != nil {
			if err := requireScopedExecutionSuccessor(host.owner.scoped, claimed.scoped); err != nil {
				return "", nil, nil, err
			}
		}
	}
	id, err := controllerUUID()
	if err != nil {
		return "", nil, nil, err
	}
	if host.owner != nil {
		host.owner.close()
	}
	host.owner, host.service, host.grant = claimed, claimed.service, id
	if host.bootstrap != "" && len(host.process) == 0 {
		host.emptySince = time.Now()
	}
	host.changed()
	claimed = nil
	return id, host.generationFloors(), host.snapshotProcesses(), nil
}

func (host *executionHost) hasProcesses() bool {
	host.mu.Lock()
	defer host.mu.Unlock()
	return len(host.process) != 0
}

func (host *executionHost) park() bool {
	host.mu.Lock()
	defer host.mu.Unlock()
	if host.parking || len(host.process) != 0 || !host.closing && time.Since(host.emptySince) < executionIdle {
		return false
	}
	host.closing = true
	host.changed()
	if host.owner != nil {
		host.owner.close()
		host.owner = nil
	}
	return true
}

func (host *executionHost) finishParking() {
	host.mu.Lock()
	defer host.mu.Unlock()
	host.parking = false
	host.closing = true
}

func (process *executionProcess) append(data []byte) {
	process.mu.Lock()
	defer process.mu.Unlock()
	if process.buffer == nil {
		process.buffer = make([]byte, executionSpoolLimit)
	}
	start := process.next % executionSpoolLimit
	written := copy(process.buffer[start:], data)
	copy(process.buffer, data[written:])
	process.next += uint64(len(data))
	if process.changed != nil {
		process.changed()
	}
}

func (process *executionProcess) read(after uint64, limit int) (first, next, cursor uint64, data []byte) {
	next = process.next
	if next > executionSpoolLimit {
		first = next - executionSpoolLimit
	}
	cursor = max(after, first)
	length := min(uint64(limit), next-cursor)
	if length != 0 {
		data = make([]byte, length)
		copied := copy(data, process.buffer[cursor%executionSpoolLimit:])
		copy(data[copied:], process.buffer)
	}
	return first, next, cursor + length, data
}

func (process *executionProcess) input(request executionRequest) error {
	if request.Sequence == 0 || len(request.Input) == 0 || len(request.Input) > 4096 || !controllerActivationPattern.MatchString(request.OperationID) {
		return errors.New("Execution Input Identity Is Invalid")
	}
	hash := controllerBytesDigest(request.Input)
	if request.Sequence < process.status.NextInput {
		if request.Sequence == process.status.NextInput-1 && request.OperationID == process.lastInput && hash == process.inputHash {
			if process.inputError != "" {
				return errors.New(process.inputError)
			}
			return nil
		}
		return errors.New("Execution Input Was Already Consumed. Recover Its Original Receipt")
	}
	if request.Sequence != process.status.NextInput || process.status.Phase != executionReleased || process.status.StopRequested || request.OperationID == process.lastInput {
		return errors.New("Execution Input Sequence Changed Or Process Is Terminal")
	}
	process.lastInput, process.inputHash, process.inputError = request.OperationID, hash, ""
	process.status.NextInput++
	if err := process.write(request.Input); err != nil {
		process.inputError = "Execution Input Delivery Is Uncertain. Recover Its Original Receipt"
		return errors.New(process.inputError)
	}
	return nil
}

func validExecutionProcessID(value string) bool {
	namespace, id, found := strings.Cut(value, ":")
	return found && len(namespace) <= 64 && controllerToken(namespace) && id != "" && len(id) <= 880 &&
		strings.TrimSpace(id) == id && strings.IndexFunc(id, unicode.IsControl) < 0
}

func validExecutionSize(rows, columns uint16) bool {
	return rows > 0 && rows <= 1024 && columns > 0 && columns <= 1024
}

func readExecutionFrame(input io.Reader, value any) error {
	var header [4]byte
	if _, err := io.ReadFull(input, header[:]); err != nil {
		return err
	}
	size := binary.BigEndian.Uint32(header[:])
	if size == 0 || size > executionFrameLimit {
		return errors.New("Execution Frame Is Outside Its Limit")
	}
	raw := make([]byte, size)
	if _, err := io.ReadFull(input, raw); err != nil {
		return err
	}
	decoder := json.NewDecoder(bytes.NewReader(raw))
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(value); err != nil {
		return err
	}
	if err := decoder.Decode(new(any)); err != io.EOF {
		return errors.New("Execution Frame Has Trailing Data")
	}
	return nil
}

func writeExecutionFrame(output io.Writer, value any) error {
	raw, err := json.Marshal(value)
	if err != nil {
		return err
	}
	if len(raw) > executionFrameLimit {
		return errors.New("Execution Reply Is Outside Its Limit")
	}
	var header [4]byte
	binary.BigEndian.PutUint32(header[:], uint32(len(raw)))
	if _, err := output.Write(header[:]); err != nil {
		return err
	}
	_, err = output.Write(raw)
	return err
}
