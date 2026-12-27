package main

import (
	"crypto/rand"
	_ "embed"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"sort"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

//go:embed ui.html
var uiHTML []byte

const discoveryPort = 45454

type Config struct {
	ID      string `json:"id"`
	Name    string `json:"name"`
	NameSet bool   `json:"nameSet"`
}

type Beacon struct {
	App  string `json:"app"`
	ID   string `json:"id"`
	Name string `json:"name"`
	Type string `json:"type"`
	Port int    `json:"port"`
}

type Peer struct {
	ID       string `json:"id"`
	Name     string `json:"name"`
	Type     string `json:"type"`
	IP       string `json:"ip"`
	Port     int    `json:"port"`
	LastSeen int64  `json:"-"`
}

type ReceivedItem struct {
	ID        string `json:"id"`
	Type      string `json:"type"` // "text" or "file"
	Sender    string `json:"sender"`
	Text      string `json:"text,omitempty"`
	FileName  string `json:"fileName,omitempty"`
	FileSize  int64  `json:"fileSize,omitempty"`
	FilePath  string `json:"filePath,omitempty"`
	Timestamp string `json:"timestamp"`
}

type TransferState struct {
	Active     bool    `json:"active"`
	Direction  string  `json:"direction"` // "sending" or "receiving"
	PeerName   string  `json:"peerName"`
	FileName   string  `json:"fileName"`
	BytesDone  int64   `json:"bytesDone"`
	BytesTotal int64   `json:"bytesTotal"`
	SpeedMBps  float64 `json:"speedMBps"`
}

type AppState struct {
	mu           sync.Mutex
	config       Config
	lanPort      int
	downloadsDir string
	peers        map[string]*Peer
	received     []ReceivedItem
	transfer     TransferState
	lastPoll     atomic.Int64
	hasPolled    atomic.Bool
}

var app = &AppState{
	peers: make(map[string]*Peer),
}

func main() {
	app.downloadsDir = getDownloadsDir()
	_ = os.MkdirAll(app.downloadsDir, 0755)
	app.config = loadOrCreateConfig()

	lanLn, lanPort := startLANServer()
	app.lanPort = lanPort
	defer lanLn.Close()

	go startUDPListener()
	go startUDPBroadcaster()
	go startPeerCleaner()

	uiPort := startUIServer()
	appURL := fmt.Sprintf("http://127.0.0.1:%d", uiPort)
	openAppWindow(appURL)

	// Watchdog: cleanly exit 8s after the UI window is closed
	for {
		time.Sleep(2 * time.Second)
		if app.hasPolled.Load() && time.Since(time.Unix(app.lastPoll.Load(), 0)) > 8*time.Second {
			os.Exit(0)
		}
	}
}

func generateID() string {
	b := make([]byte, 8)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}

func configPath() string {
	dir, err := os.UserConfigDir()
	if err != nil {
		dir = "."
	}
	return filepath.Join(dir, "SwiftDrop", "config.json")
}

func getDownloadsDir() string {
	home, err := os.UserHomeDir()
	if err != nil {
		return "SwiftDrop_Downloads"
	}
	return filepath.Join(home, "Downloads", "SwiftDrop")
}

func loadOrCreateConfig() Config {
	p := configPath()
	data, err := os.ReadFile(p)
	if err == nil {
		var cfg Config
		if json.Unmarshal(data, &cfg) == nil && cfg.ID != "" {
			if strings.TrimSpace(cfg.Name) == "" {
				cfg.Name = defaultDeviceName()
			}
			return cfg
		}
	}
	cfg := Config{
		ID:      generateID(),
		Name:    defaultDeviceName(),
		NameSet: false,
	}
	saveConfig(cfg)
	return cfg
}

func saveConfig(cfg Config) {
	p := configPath()
	_ = os.MkdirAll(filepath.Dir(p), 0755)
	data, _ := json.MarshalIndent(cfg, "", "  ")
	_ = os.WriteFile(p, data, 0644)
}

func defaultDeviceName() string {
	h, err := os.Hostname()
	if err != nil || strings.TrimSpace(h) == "" {
		return "Windows PC"
	}
	return h
}

func startLANServer() (net.Listener, int) {
	mux := http.NewServeMux()
	mux.HandleFunc("/text", handleReceiveText)
	mux.HandleFunc("/file", handleReceiveFile)

	var ln net.Listener
	var err error
	port := 45455
	for p := 45455; p <= 45465; p++ {
		ln, err = net.Listen("tcp4", fmt.Sprintf(":%d", p))
		if err == nil {
			port = p
			break
		}
	}
	if ln == nil {
		ln, err = net.Listen("tcp4", ":0")
		if err != nil {
			os.Exit(1)
		}
		port = ln.Addr().(*net.TCPAddr).Port
	}

	srv := &http.Server{Handler: mux}
	go func() { _ = srv.Serve(ln) }()
	return ln, port
}

func handleReceiveText(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, "Method not allowed", http.StatusMethodNotAllowed)
		return
	}
	sender, _ := url.QueryUnescape(r.Header.Get("X-Sender-Name"))
	if strings.TrimSpace(sender) == "" {
		sender = "Unknown Device"
	}
	body, err := io.ReadAll(io.LimitReader(r.Body, 5*1024*1024))
	if err != nil {
		http.Error(w, "Read failed", http.StatusBadRequest)
		return
	}

	item := ReceivedItem{
		ID:        generateID(),
		Type:      "text",
		Sender:    sender,
		Text:      string(body),
		Timestamp: time.Now().Format("03:04 PM"),
	}
	app.mu.Lock()
	app.received = append([]ReceivedItem{item}, app.received...)
	if len(app.received) > 50 {
		app.received = app.received[:50]
	}
	app.mu.Unlock()

	w.WriteHeader(http.StatusOK)
	_, _ = w.Write([]byte("OK"))
}

func uniqueFilePath(dir, name string) string {
	clean := filepath.Base(strings.ReplaceAll(name, "\\", "/"))
	if clean == "." || clean == "/" || clean == "" {
		clean = "file_" + strconv.FormatInt(time.Now().Unix(), 10)
	}
	dest := filepath.Join(dir, clean)
	if _, err := os.Stat(dest); os.IsNotExist(err) {
		return dest
	}
	ext := filepath.Ext(clean)
	base := strings.TrimSuffix(clean, ext)
	for i := 1; i < 10000; i++ {
		candidate := filepath.Join(dir, fmt.Sprintf("%s (%d)%s", base, i, ext))
		if _, err := os.Stat(candidate); os.IsNotExist(err) {
			return candidate
		}
	}
	return dest
}

type progressReader struct {
	r         io.Reader
	total     int64
	done      int64
	startTime time.Time
	lastTick  time.Time
	onUpdate  func(done int64, speedMBps float64)
}

func (p *progressReader) Read(buf []byte) (int, error) {
	n, err := p.r.Read(buf)
	if n > 0 {
		p.done += int64(n)
		now := time.Now()
		if now.Sub(p.lastTick) >= 100*time.Millisecond || err == io.EOF {
			elapsed := now.Sub(p.startTime).Seconds()
			speed := 0.0
			if elapsed > 0.01 {
				speed = (float64(p.done) / (1024 * 1024)) / elapsed
			}
			p.lastTick = now
			p.onUpdate(p.done, speed)
		}
	}
	return n, err
}

func handleReceiveFile(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, "Method not allowed", http.StatusMethodNotAllowed)
		return
	}
	sender, _ := url.QueryUnescape(r.Header.Get("X-Sender-Name"))
	if strings.TrimSpace(sender) == "" {
		sender = "Unknown Device"
	}
	fileName, _ := url.QueryUnescape(r.Header.Get("X-File-Name"))
	if strings.TrimSpace(fileName) == "" {
		fileName = "received_file"
	}

	_ = os.MkdirAll(app.downloadsDir, 0755)
	destPath := uniqueFilePath(app.downloadsDir, fileName)
	out, err := os.Create(destPath)
	if err != nil {
		http.Error(w, "Cannot create file", http.StatusInternalServerError)
		return
	}

	total := r.ContentLength
	app.mu.Lock()
	app.transfer = TransferState{
		Active:     true,
		Direction:  "receiving",
		PeerName:   sender,
		FileName:   filepath.Base(destPath),
		BytesTotal: total,
	}
	app.mu.Unlock()

	pr := &progressReader{
		r:         r.Body,
		total:     total,
		startTime: time.Now(),
		onUpdate: func(done int64, speed float64) {
			app.mu.Lock()
			app.transfer.BytesDone = done
			app.transfer.SpeedMBps = speed
			app.mu.Unlock()
		},
	}

	written, copyErr := io.Copy(out, pr)
	_ = out.Close()

	app.mu.Lock()
	app.transfer = TransferState{Active: false}
	app.mu.Unlock()

	if copyErr != nil {
		_ = os.Remove(destPath)
		http.Error(w, "Transfer interrupted", http.StatusInternalServerError)
		return
	}

	item := ReceivedItem{
		ID:        generateID(),
		Type:      "file",
		Sender:    sender,
		FileName:  filepath.Base(destPath),
		FileSize:  written,
		FilePath:  destPath,
		Timestamp: time.Now().Format("03:04 PM"),
	}
	app.mu.Lock()
	app.received = append([]ReceivedItem{item}, app.received...)
	if len(app.received) > 50 {
		app.received = app.received[:50]
	}
	app.mu.Unlock()

	w.WriteHeader(http.StatusOK)
	_, _ = w.Write([]byte("OK"))
}

func startUDPListener() {
	addr := &net.UDPAddr{Port: discoveryPort}
	conn, err := net.ListenUDP("udp4", addr)
	if err != nil {
		return
	}
	defer conn.Close()

	buf := make([]byte, 2048)
	for {
		n, remote, err := conn.ReadFromUDP(buf)
		if err != nil {
			continue
		}
		var b Beacon
		if json.Unmarshal(buf[:n], &b) != nil || b.App != "swiftdrop" || b.ID == "" {
			continue
		}
		app.mu.Lock()
		if b.ID != app.config.ID {
			app.peers[b.ID] = &Peer{
				ID:       b.ID,
				Name:     b.Name,
				Type:     b.Type,
				IP:       remote.IP.String(),
				Port:     b.Port,
				LastSeen: time.Now().Unix(),
			}
		}
		app.mu.Unlock()
	}
}

func getBroadcastTargets() []string {
	seen := map[string]bool{"255.255.255.255": true}
	targets := []string{"255.255.255.255"}
	ifaces, err := net.Interfaces()
	if err != nil {
		return targets
	}
	for _, iface := range ifaces {
		if iface.Flags&net.FlagUp == 0 || iface.Flags&net.FlagLoopback != 0 {
			continue
		}
		addrs, err := iface.Addrs()
		if err != nil {
			continue
		}
		for _, a := range addrs {
			ipnet, ok := a.(*net.IPNet)
			if !ok {
				continue
			}
			ip4 := ipnet.IP.To4()
			if ip4 == nil || ip4.IsLoopback() || len(ipnet.Mask) != 4 {
				continue
			}
			bcast := net.IPv4(
				ip4[0]|^ipnet.Mask[0],
				ip4[1]|^ipnet.Mask[1],
				ip4[2]|^ipnet.Mask[2],
				ip4[3]|^ipnet.Mask[3],
			).String()
			if !seen[bcast] {
				seen[bcast] = true
				targets = append(targets, bcast)
			}
		}
	}
	return targets
}

func getLocalIPs() []string {
	var ips []string
	ifaces, err := net.Interfaces()
	if err != nil {
		return ips
	}
	for _, iface := range ifaces {
		if iface.Flags&net.FlagUp == 0 || iface.Flags&net.FlagLoopback != 0 {
			continue
		}
		addrs, err := iface.Addrs()
		if err != nil {
			continue
		}
		for _, a := range addrs {
			if ipnet, ok := a.(*net.IPNet); ok {
				if ip4 := ipnet.IP.To4(); ip4 != nil && !ip4.IsLoopback() {
					ips = append(ips, ip4.String())
				}
			}
		}
	}
	return ips
}

func startUDPBroadcaster() {
	conn, err := net.ListenUDP("udp4", &net.UDPAddr{Port: 0})
	if err != nil {
		return
	}
	defer conn.Close()

	for {
		app.mu.Lock()
		payload, _ := json.Marshal(Beacon{
			App:  "swiftdrop",
			ID:   app.config.ID,
			Name: app.config.Name,
			Type: "pc",
			Port: app.lanPort,
		})
		app.mu.Unlock()

		for _, target := range getBroadcastTargets() {
			if ip := net.ParseIP(target); ip != nil {
				_, _ = conn.WriteToUDP(payload, &net.UDPAddr{IP: ip, Port: discoveryPort})
			}
		}
		time.Sleep(1500 * time.Millisecond)
	}
}

func startPeerCleaner() {
	for {
		time.Sleep(2 * time.Second)
		cutoff := time.Now().Unix() - 6
		app.mu.Lock()
		for id, p := range app.peers {
			if p.LastSeen < cutoff {
				delete(app.peers, id)
			}
		}
		app.mu.Unlock()
	}
}

func startUIServer() int {
	mux := http.NewServeMux()
	mux.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		_, _ = w.Write(uiHTML)
	})

	mux.HandleFunc("/api/state", func(w http.ResponseWriter, r *http.Request) {
		app.hasPolled.Store(true)
		app.lastPoll.Store(time.Now().Unix())

		app.mu.Lock()
		peers := make([]Peer, 0, len(app.peers))
		for _, p := range app.peers {
			peers = append(peers, *p)
		}
		sort.Slice(peers, func(i, j int) bool {
			if peers[i].Name == peers[j].Name {
				return peers[i].ID < peers[j].ID
			}
			return strings.ToLower(peers[i].Name) < strings.ToLower(peers[j].Name)
		})

		resp := map[string]any{
			"myId":         app.config.ID,
			"myName":       app.config.Name,
			"nameSet":      app.config.NameSet,
			"localIPs":     getLocalIPs(),
			"peers":        peers,
			"received":     app.received,
			"transfer":     app.transfer,
			"downloadsDir": app.downloadsDir,
		}
		app.mu.Unlock()

		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(resp)
	})

	mux.HandleFunc("/api/name", func(w http.ResponseWriter, r *http.Request) {
		var body struct {
			Name string `json:"name"`
		}
		if json.NewDecoder(r.Body).Decode(&body) != nil || strings.TrimSpace(body.Name) == "" {
			http.Error(w, "Invalid name", http.StatusBadRequest)
			return
		}
		app.mu.Lock()
		app.config.Name = strings.TrimSpace(body.Name)
		app.config.NameSet = true
		saveConfig(app.config)
		app.mu.Unlock()
		w.WriteHeader(http.StatusOK)
	})

	mux.HandleFunc("/api/send-text", func(w http.ResponseWriter, r *http.Request) {
		var body struct {
			IP   string `json:"ip"`
			Port int    `json:"port"`
			Text string `json:"text"`
		}
		if json.NewDecoder(r.Body).Decode(&body) != nil || body.IP == "" {
			http.Error(w, "Bad request", http.StatusBadRequest)
			return
		}
		app.mu.Lock()
		myName := app.config.Name
		app.mu.Unlock()

		req, err := http.NewRequest(http.MethodPost, fmt.Sprintf("http://%s:%d/text", body.IP, body.Port), strings.NewReader(body.Text))
		if err != nil {
			http.Error(w, err.Error(), http.StatusInternalServerError)
			return
		}
		req.Header.Set("Content-Type", "text/plain; charset=utf-8")
		req.Header.Set("X-Sender-Name", url.QueryEscape(myName))

		client := &http.Client{Timeout: 10 * time.Second}
		resp, err := client.Do(req)
		if err != nil {
			http.Error(w, "Could not reach device", http.StatusBadGateway)
			return
		}
		_ = resp.Body.Close()
		w.WriteHeader(http.StatusOK)
	})

	mux.HandleFunc("/api/send-file", func(w http.ResponseWriter, r *http.Request) {
		targetIP := r.Header.Get("X-Target-IP")
		targetPort, _ := strconv.Atoi(r.Header.Get("X-Target-Port"))
		targetName, _ := url.QueryUnescape(r.Header.Get("X-Target-Name"))
		fileName, _ := url.QueryUnescape(r.Header.Get("X-File-Name"))
		if targetIP == "" || targetPort == 0 || fileName == "" {
			http.Error(w, "Missing transfer headers", http.StatusBadRequest)
			return
		}

		app.mu.Lock()
		myName := app.config.Name
		app.transfer = TransferState{
			Active:     true,
			Direction:  "sending",
			PeerName:   targetName,
			FileName:   fileName,
			BytesTotal: r.ContentLength,
		}
		app.mu.Unlock()

		pr := &progressReader{
			r:         r.Body,
			total:     r.ContentLength,
			startTime: time.Now(),
			onUpdate: func(done int64, speed float64) {
				app.mu.Lock()
				app.transfer.BytesDone = done
				app.transfer.SpeedMBps = speed
				app.mu.Unlock()
			},
		}

		req, err := http.NewRequest(http.MethodPost, fmt.Sprintf("http://%s:%d/file", targetIP, targetPort), pr)
		if err != nil {
			app.mu.Lock()
			app.transfer = TransferState{Active: false}
			app.mu.Unlock()
			http.Error(w, err.Error(), http.StatusInternalServerError)
			return
		}
		req.ContentLength = r.ContentLength
		req.Header.Set("X-Sender-Name", url.QueryEscape(myName))
		req.Header.Set("X-File-Name", url.QueryEscape(fileName))

		client := &http.Client{}
		resp, err := client.Do(req)

		app.mu.Lock()
		app.transfer = TransferState{Active: false}
		app.mu.Unlock()

		if err != nil {
			http.Error(w, "Failed to send file", http.StatusBadGateway)
			return
		}
		_ = resp.Body.Close()
		w.WriteHeader(http.StatusOK)
	})

	mux.HandleFunc("/api/open-downloads", func(w http.ResponseWriter, r *http.Request) {
		_ = os.MkdirAll(app.downloadsDir, 0755)
		if runtime.GOOS == "windows" {
			_ = exec.Command("explorer", app.downloadsDir).Start()
		}
		w.WriteHeader(http.StatusOK)
	})

	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		os.Exit(1)
	}
	go func() { _ = http.Serve(ln, mux) }()
	return ln.Addr().(*net.TCPAddr).Port
}

func openAppWindow(appURL string) {
	if runtime.GOOS != "windows" {
		return
	}
	profileDir := filepath.Join(os.TempDir(), "SwiftDropAppProfile")
	browsers := []string{
		`C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe`,
		`C:\Program Files\Microsoft\Edge\Application\msedge.exe`,
		`C:\Program Files\Google\Chrome\Application\chrome.exe`,
		`C:\Program Files (x86)\Google\Chrome\Application\chrome.exe`,
	}
	for _, b := range browsers {
		if _, err := os.Stat(b); err == nil {
			cmd := exec.Command(b, "--app="+appURL, "--window-size=920,680", "--user-data-dir="+profileDir)
			if cmd.Start() == nil {
				return
			}
		}
	}
	_ = exec.Command("rundll32", "url.dll,FileProtocolHandler", appURL).Start()
}
