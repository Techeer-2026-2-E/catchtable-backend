// 고도화 전후 측정용 부하 생성기. 표준 라이브러리만 쓴다.
//
//	loadgen waiting -base URL -store 1 -members 10001 -users 10000 -window 1s -bg-store 2 -bg-members 30001 -bg-rate 5 -out file
//	loadgen notify  -base URL -store 1 -owner 1 -members 1001 -n 100 -calls 50 -mode connected|churn|offline -out file
//
// 결과는 한 줄에 JSON 하나(JSONL). 시각은 모두 이 프로세스의 단조 시계 기준 ms(t0 = 측정 시작)다.
package main

import (
	"bufio"
	"bytes"
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"math/rand"
	"net/http"
	"os"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

var (
	t0  time.Time
	out *json.Encoder
	mu  sync.Mutex
)

func ms() float64 { return float64(time.Since(t0).Microseconds()) / 1000 }

func emit(v any) {
	mu.Lock()
	defer mu.Unlock()
	_ = out.Encode(v)
}

func client(timeout time.Duration) *http.Client {
	return &http.Client{Timeout: timeout, Transport: &http.Transport{
		MaxIdleConns: 20000, MaxIdleConnsPerHost: 20000, IdleConnTimeout: 90 * time.Second,
		DisableCompression: true,
	}}
}

type reply struct {
	ReceiptID      string `json:"receiptId"`
	WaitingID      int64  `json:"waitingId"`
	WaitNumber     int    `json:"waitNumber"`
	IntakeSequence int64  `json:"intakeSequence"`
	Status         string `json:"status"`
	Code           string `json:"code"`
}

func do(c *http.Client, method, url string, member int64, body any, key string) (int, reply, http.Header, error) {
	var rd io.Reader
	if body != nil {
		b, _ := json.Marshal(body)
		rd = bytes.NewReader(b)
	}
	req, _ := http.NewRequest(method, url, rd)
	req.Header.Set("X-Member-Id", strconv.FormatInt(member, 10))
	req.Header.Set("Content-Type", "application/json")
	if key != "" {
		req.Header.Set("Idempotency-Key", key)
	}
	resp, err := c.Do(req)
	if err != nil {
		return 0, reply{}, nil, err
	}
	defer resp.Body.Close()
	data, err := io.ReadAll(resp.Body)
	var r reply
	_ = json.Unmarshal(data, &r)
	return resp.StatusCode, r, resp.Header, err
}

// ---------- waiting ----------

type wrec struct {
	K           string  `json:"k"`
	Store       int64   `json:"store"`
	Member      int64   `json:"member"`
	Sched       float64 `json:"sched"`
	Send        float64 `json:"send"`
	Resp        float64 `json:"resp"`
	Status      int     `json:"status"`
	Err         string  `json:"err,omitempty"`
	RetryAfter  string  `json:"retryAfter,omitempty"`
	Code        string  `json:"code,omitempty"`
	Receipt     string  `json:"receipt,omitempty"`
	Seq         int64   `json:"seq,omitempty"`
	WaitNumber  int     `json:"waitNumber,omitempty"`
	Number      float64 `json:"number,omitempty"` // 번호를 처음 확인한 시각
	SSE         bool    `json:"sse,omitempty"`
	SSEConnect  int64   `json:"sseConnect,omitempty"` // connect 이벤트 수(접속 성공)
	SSEFail     int64   `json:"sseFail,omitempty"`    // 구독 연결 실패
	SSEClosed   int64   `json:"sseClosed,omitempty"`  // 번호 확인 전에 끊긴 수
	SSEEvents   int64   `json:"sseEvents,omitempty"`  // connect 외 이벤트 수
	EventAt     float64 `json:"eventAt,omitempty"`    // 재조회보다 먼저 받은 번호 발급 이벤트로 재조회를 시작한 시각
	EventAnyAt  float64 `json:"eventAnyAt,omitempty"` // 번호 발급 이벤트가 처음 도착한 시각(재조회보다 늦어도 기록, 번호 확인 뒤 최대 3초)
	Polls       int     `json:"polls"`
	PollErrors  int     `json:"pollErrors"`
	FinalStatus string  `json:"finalStatus,omitempty"`
}

// sendAck: 수신 확인(N3). 연결 인사와 id 없는 이벤트는 건너뛴다.
func sendAck(c *http.Client, base string, member int64, name, id string) {
	if name == "connect" || id == "" {
		return
	}
	go func() {
		st, _, _, err := do(c, "POST", base+"/api/user/notifications/"+id+"/ack", member, nil, "")
		rec := map[string]any{"k": "ack", "member": member, "name": name, "status": st, "at": ms()}
		if err != nil {
			rec["err"] = err.Error()
		}
		emit(rec)
	}()
}

// sseOpts: 웨이팅 고객이 접수 2초 전부터 알림을 구독하고, 번호 발급 이벤트를 받으면 바로 대기표를 다시 조회한다(W1).
type sseOpts struct {
	on    bool
	ack   bool
	event string
	sc    *http.Client
}

func waitingUser(c *http.Client, base string, store, member int64, sched time.Duration, pollMax time.Duration, wg *sync.WaitGroup, so sseOpts) {
	defer wg.Done()
	var notified chan struct{}
	var sseAt float64
	var sseConnect, sseFail, sseClosed, sseEvents int64 // 구독 연결 상태(콜백은 다른 고루틴)
	var eventAnyUs int64                                // 번호 발급 이벤트가 (재조회보다 늦더라도) 처음 도착한 시각(µs, t0 기준)
	arrived := make(chan struct{})
	var arrivedOnce sync.Once
	if so.on {
		notified = make(chan struct{}, 1)
		stop := make(chan struct{})
		defer close(stop)
		var sw sync.WaitGroup
		var dummy int64
		sw.Add(1)
		time.Sleep(time.Until(t0.Add(sched - 2*time.Second)))
		go subscribe(so.sc, base, member, 0, 0, stop, &dummy, &sw, func(name, id string) {
			switch name {
			case "connect":
				atomic.AddInt64(&sseConnect, 1)
			case "@connect-failed":
				atomic.AddInt64(&sseFail, 1)
				return
			case "@closed":
				atomic.AddInt64(&sseClosed, 1)
				return
			default:
				atomic.AddInt64(&sseEvents, 1)
			}
			if so.ack {
				sendAck(c, base, member, name, id)
			}
			if name == so.event {
				atomic.CompareAndSwapInt64(&eventAnyUs, 0, time.Since(t0).Microseconds())
				arrivedOnce.Do(func() { close(arrived) })
				select {
				case notified <- struct{}{}:
				default:
				}
			}
		}, false)
	}
	time.Sleep(time.Until(t0.Add(sched)))
	r := wrec{K: "w", Store: store, Member: member, Sched: float64(sched.Microseconds()) / 1000, Send: ms(), SSE: so.on}
	key := fmt.Sprintf("cth-%d-%d-%d", store, member, rand.Int63())
	st, body, h, err := do(c, "POST", base+"/api/user/waitings", member, map[string]any{"storeId": store, "partyCount": 2}, key)
	r.Resp, r.Status, r.Code = ms(), st, body.Code
	if err != nil {
		r.Err = err.Error()
		emit(r)
		return
	}
	r.Receipt, r.Seq, r.WaitNumber, r.FinalStatus = body.ReceiptID, body.IntakeSequence, body.WaitNumber, body.Status
	if h != nil {
		r.RetryAfter = h.Get("Retry-After")
	}
	if r.WaitNumber > 0 {
		r.Number = r.Resp
	} else if st == 202 && r.Receipt != "" {
		deadline := time.Now().Add(pollMax)
		wait := retryAfter(h)
		for time.Now().Before(deadline) {
			select {
			case <-time.After(wait):
			case <-notified: // 발급 이벤트를 받으면 기다리지 않고 바로 조회
				if sseAt == 0 {
					sseAt = ms()
				}
			}
			pst, p, ph, perr := do(c, "GET", base+"/api/user/waitings/receipts/"+r.Receipt, member, nil, "")
			r.Polls++
			if perr != nil || pst != 200 {
				r.PollErrors++
				wait = 2 * time.Second
				continue
			}
			r.FinalStatus = p.Status
			if p.WaitNumber > 0 {
				r.WaitNumber, r.Number = p.WaitNumber, ms()
				break
			}
			if p.Status != "PENDING" && p.Status != "PROCESSING" && p.Status != "CANCEL_REQUESTED" {
				break
			}
			wait = retryAfter(ph)
		}
	}
	r.EventAt = sseAt
	if so.on && r.Number > 0 { // 재조회로 번호를 먼저 받아도 구독을 3초 더 열어 늦은 이벤트를 기다린다
		select {
		case <-arrived:
		case <-time.After(3 * time.Second):
		}
	}
	if us := atomic.LoadInt64(&eventAnyUs); us > 0 {
		r.EventAnyAt = float64(us) / 1000
	}
	r.SSEConnect, r.SSEFail, r.SSEClosed, r.SSEEvents = atomic.LoadInt64(&sseConnect), atomic.LoadInt64(&sseFail), atomic.LoadInt64(&sseClosed), atomic.LoadInt64(&sseEvents)
	emit(r)
}

func retryAfter(h http.Header) time.Duration {
	if h != nil {
		if s, err := strconv.Atoi(h.Get("Retry-After")); err == nil && s > 0 {
			return time.Duration(s) * time.Second
		}
	}
	return 2 * time.Second
}

func waitingMain(args []string) {
	fs := flag.NewFlagSet("waiting", flag.ExitOnError)
	base := fs.String("base", "http://cth-lb", "")
	store := fs.Int64("store", 1, "폭주 매장")
	members := fs.Int64("members", 10001, "폭주 매장 첫 회원 ID")
	users := fs.Int("users", 10000, "")
	window := fs.Duration("window", time.Second, "")
	bgStore := fs.Int64("bg-store", 2, "다른 매장")
	bgMembers := fs.Int64("bg-members", 30001, "")
	bgRate := fs.Float64("bg-rate", 5, "다른 매장 초당 접수")
	lead := fs.Duration("lead", 3*time.Second, "폭주 전 다른 매장 부하 시간")
	after := fs.Duration("after", 20*time.Second, "폭주 후 다른 매장 부하 시간")
	pollMax := fs.Duration("poll-max", 240*time.Second, "")
	outPath := fs.String("out", "waiting.jsonl", "")
	sse := fs.Bool("sse", false, "고객이 알림을 구독하고 번호 발급 이벤트로 재조회한다(W1)")
	sseRatio := fs.Float64("sse-ratio", 1, "폭주 매장 고객 중 구독하는 비율(앞에서부터 100명마다 비율만큼)")
	ack := fs.Bool("ack", false, "알림 수신 확인을 보낸다(N3)")
	event := fs.String("event", "WAITING_REGISTERED", "번호 발급 이벤트 이름")
	_ = fs.Parse(args)
	done := mustCreate(*outPath)
	defer done()
	c := client(30 * time.Second)
	so := sseOpts{on: *sse, ack: *ack, event: *event, sc: &http.Client{Transport: &http.Transport{MaxIdleConnsPerHost: 20000, DisableCompression: true}}}
	t0 = time.Now().Add(*lead + 2*time.Second)                              // 폭주 시작을 0으로 둔다(구독 2초 앞서 시작)
	emit(map[string]any{"k": "t0", "epoch": float64(t0.UnixMicro()) / 1e6}) // DB 시각(epoch)과 맞추기 위한 기준
	var wg sync.WaitGroup
	for i := 0; i < *users; i++ {
		wg.Add(1)
		su := so
		su.on = *sse && float64(i%100) < *sseRatio*100 // 결정적으로 고른다(20%면 i%100 < 20)
		go waitingUser(c, *base, *store, *members+int64(i), time.Duration(int64(*window)*int64(i)/int64(*users)), *pollMax, &wg, su)
	}
	if *bgRate > 0 {
		n := int(((*lead + *window + *after).Seconds()) * *bgRate)
		for i := 0; i < n; i++ {
			wg.Add(1)
			go waitingUser(c, *base, *bgStore, *bgMembers+int64(i), -*lead+time.Duration(float64(i)/(*bgRate)*float64(time.Second)), *pollMax, &wg, sseOpts{})
		}
	}
	wg.Wait()
	emit(map[string]any{"k": "end", "at": ms()})
}

// ---------- notify ----------

type ev struct {
	K      string  `json:"k"`
	Member int64   `json:"member"`
	Conn   int     `json:"conn"`
	Name   string  `json:"name,omitempty"`
	ID     string  `json:"id,omitempty"`
	At     float64 `json:"at"`
	Err    string  `json:"err,omitempty"`
	Status int     `json:"status,omitempty"`
}

// subscribe: EventSource처럼 끊기면 3초 뒤 Last-Event-ID를 붙여 다시 연결한다. churn이면 수명이 끝날 때 스스로 끊는다.
// onEvent는 이벤트마다 불린다(nil 가능). record가 false면 이벤트 줄을 남기지 않는다(웨이팅 1만 명 구독용).
func subscribe(c *http.Client, base string, member int64, churnMin, churnMax time.Duration, stop <-chan struct{}, ready *int64, wg *sync.WaitGroup,
	onEvent func(name, id string), record bool) {
	defer wg.Done()
	last := ""
	for conn := 1; ; conn++ {
		select {
		case <-stop:
			return
		default:
		}
		req, _ := http.NewRequest("GET", fmt.Sprintf("%s/api/user/notifications/subscribe?memberId=%d", base, member), nil)
		req.Header.Set("Accept", "text/event-stream")
		if last != "" {
			req.Header.Set("Last-Event-ID", last)
		}
		done := make(chan struct{})
		var life <-chan time.Time
		if churnMax > 0 {
			life = time.After(churnMin + time.Duration(rand.Int63n(int64(churnMax-churnMin)+1)))
		}
		if record {
			emit(ev{K: "open", Member: member, Conn: conn, At: ms()})
		}
		resp, err := c.Do(req)
		if err != nil || resp.StatusCode != 200 {
			e := ev{K: "close", Member: member, Conn: conn, At: ms(), Err: "connect failed"}
			if err != nil {
				e.Err = err.Error()
			} else {
				e.Status = resp.StatusCode
				resp.Body.Close()
			}
			emit(e)
			if onEvent != nil {
				onEvent("@connect-failed", "")
			}
		} else {
			go func() {
				select {
				case <-stop:
				case <-life:
				case <-done:
				}
				resp.Body.Close()
			}()
			sc := bufio.NewScanner(resp.Body)
			name, id := "", ""
			for sc.Scan() {
				line := sc.Text()
				switch {
				case strings.HasPrefix(line, "event:"):
					name = strings.TrimSpace(line[6:])
				case strings.HasPrefix(line, "id:"):
					id = strings.TrimSpace(line[3:])
				case line == "":
					if name != "" {
						if record {
							emit(ev{K: "ev", Member: member, Conn: conn, Name: name, ID: id, At: ms()})
						}
						if onEvent != nil {
							onEvent(name, id)
						}
						if name == "connect" && conn == 1 {
							atomic.AddInt64(ready, 1)
						}
						if id != "" {
							last = id
						}
					}
					name, id = "", ""
				}
			}
			close(done)
			if record {
				emit(ev{K: "close", Member: member, Conn: conn, At: ms()})
			}
			select {
			case <-stop:
			default:
				if onEvent != nil {
					onEvent("@closed", "") // 클라이언트가 끊기 전에 서버·연결이 끊음
				}
			}
		}
		select {
		case <-stop:
			return
		case <-time.After(3 * time.Second): // EventSource 기본 재연결 간격
		}
	}
}

func notifyMain(args []string) {
	fs := flag.NewFlagSet("notify", flag.ExitOnError)
	base := fs.String("base", "http://cth-lb", "")
	store := fs.Int64("store", 1, "")
	owner := fs.Int64("owner", 1, "")
	members := fs.Int64("members", 1001, "첫 고객 ID")
	n := fs.Int("n", 100, "대기 인원")
	calls := fs.Int("calls", 50, "호출 수(앞 순번부터)")
	interval := fs.Duration("interval", 200*time.Millisecond, "호출 간격(열린 모델)")
	mode := fs.String("mode", "connected", "connected | churn | offline")
	churnMin := fs.Duration("churn-min", 4*time.Second, "")
	churnMax := fs.Duration("churn-max", 10*time.Second, "")
	tail := fs.Duration("tail", 10*time.Second, "마지막 호출 뒤 기다리는 시간")
	outPath := fs.String("out", "notify.jsonl", "")
	ack := fs.Bool("ack", false, "이벤트를 받으면 바로 수신 확인(N3)을 보낸다")
	_ = fs.Parse(args)
	done := mustCreate(*outPath)
	defer done()
	c := client(30 * time.Second)
	t0 = time.Now()

	// 1) 대기열 만들기: 기존(장부 아님) 경로라 201로 웨이팅 번호를 바로 받는다.
	waitings := make([]int64, *n)
	var wg sync.WaitGroup
	sem := make(chan struct{}, 16)
	var seedFail int64
	for i := 0; i < *n; i++ {
		wg.Add(1)
		sem <- struct{}{}
		go func(i int) {
			defer func() { <-sem; wg.Done() }()
			st, r, _, err := do(c, "POST", *base+"/api/user/waitings", *members+int64(i), map[string]any{"storeId": *store, "partyCount": 2}, "")
			if err != nil || st/100 != 2 || r.WaitingID == 0 {
				atomic.AddInt64(&seedFail, 1)
				emit(map[string]any{"k": "seed-fail", "member": *members + int64(i), "status": st, "code": r.Code})
				return
			}
			waitings[i] = r.WaitingID
		}(i)
	}
	wg.Wait()
	emit(map[string]any{"k": "seeded", "n": *n, "failed": seedFail, "at": ms()})

	// 2) 구독
	stop := make(chan struct{})
	var ready int64
	var subs sync.WaitGroup
	sc := &http.Client{Transport: &http.Transport{MaxIdleConnsPerHost: 10000, DisableCompression: true}}
	if *mode != "offline" {
		cmin, cmax := time.Duration(0), time.Duration(0)
		if *mode == "churn" {
			cmin, cmax = *churnMin, *churnMax
		}
		for i := 0; i < *n; i++ {
			subs.Add(1)
			member := *members + int64(i)
			var on func(string, string)
			if *ack {
				on = func(name, id string) { sendAck(c, *base, member, name, id) }
			}
			go subscribe(sc, *base, member, cmin, cmax, stop, &ready, &subs, on, true)
		}
		deadline := time.Now().Add(20 * time.Second)
		for atomic.LoadInt64(&ready) < int64(*n) && time.Now().Before(deadline) {
			time.Sleep(50 * time.Millisecond)
		}
		emit(map[string]any{"k": "ready", "connected": atomic.LoadInt64(&ready), "at": ms()})
		time.Sleep(2 * time.Second)
	}

	// 3) 점주 호출: 앞 순번부터 interval 간격(열린 모델)
	var cw sync.WaitGroup
	start := time.Now()
	for i := 0; i < *calls && i < *n; i++ {
		if waitings[i] == 0 {
			continue
		}
		cw.Add(1)
		go func(i int) {
			defer cw.Done()
			time.Sleep(time.Until(start.Add(time.Duration(i) * *interval)))
			send := ms()
			st, r, _, err := do(c, "POST", fmt.Sprintf("%s/api/owner/waitings/%d/call", *base, waitings[i]), *owner, nil, "")
			rec := map[string]any{"k": "call", "member": *members + int64(i), "waiting": waitings[i], "send": send, "resp": ms(), "status": st, "code": r.Code}
			if err != nil {
				rec["err"] = err.Error()
			}
			emit(rec)
		}(i)
	}
	cw.Wait()
	time.Sleep(*tail)
	close(stop)
	subs.Wait()
	emit(map[string]any{"k": "end", "at": ms()})
}

// mustCreate는 결과 파일을 열고, 버퍼를 비우고 닫는 함수를 돌려준다.
func mustCreate(p string) func() {
	f, err := os.Create(p)
	if err != nil {
		panic(err)
	}
	w := bufio.NewWriterSize(f, 1<<20)
	out = json.NewEncoder(w)
	return func() { mu.Lock(); w.Flush(); f.Close(); mu.Unlock() }
}

func main() {
	if len(os.Args) < 2 {
		fmt.Fprintln(os.Stderr, "usage: loadgen waiting|notify [flags]")
		os.Exit(2)
	}
	switch os.Args[1] {
	case "waiting":
		waitingMain(os.Args[2:])
	case "notify":
		notifyMain(os.Args[2:])
	default:
		os.Exit(2)
	}
}
