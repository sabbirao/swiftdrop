package main

import (
	"bytes"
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
	"syscall"
	"time"
	"unsafe"
)

//go:embed ui.html
var uiHTML []byte

const discoveryPort = 45454

var (
	user32                       = syscall.NewLazyDLL("user32.dll")
	shell32                      = syscall.NewLazyDLL("shell32.dll")
	kernel32                     = syscall.NewLazyDLL("kernel32.dll")
	procAllowSetForegroundWindow = user32.NewProc("AllowSetForegroundWindow")
	procGetForegroundWindow      = user32.NewProc("GetForegroundWindow")
	procGetWindowThreadProcessId = user32.NewProc("GetWindowThreadProcessId")
	procAttachThreadInput        = user32.NewProc("AttachThreadInput")
	procShowWindow               = user32.NewProc("ShowWindow")
	procIsIconic                 = user32.NewProc("IsIconic")
	procBringWindowToTop         = user32.NewProc("BringWindowToTop")
	procSetForegroundWindow      = user32.NewProc("SetForegroundWindow")
	procEnumWindows              = user32.NewProc("EnumWindows")
	procGetClassNameW            = user32.NewProc("GetClassNameW")
	procGetWindowTextW           = user32.NewProc("GetWindowTextW")
	procIsWindowVisible          = user32.NewProc("IsWindowVisible")
	procGetCurrentThreadId       = kernel32.NewProc("GetCurrentThreadId")
	procShellExecuteW            = shell32.NewProc("ShellExecuteW")
)

type Config struct {
	ID           string          `json:"id"`
	Name         string          `json:"name"`
	NameSet      bool            `json:"nameSet"`
	TrustedPeers map[string]bool `json:"trustedPeers"`
}

type Beacon struct {
	App   string `json:"app"`
	ID    string `json:"id"`
	Name  string `json:"name"`
	Type  string `json:"type"`
	Port  int    `json:"port"`
	Reply bool   `json:"reply,omitempty"`
}

type Peer struct {
	ID       string `json:"id"`
	Name     string `json:"name"`
	Type     string `json:"type"`
	IP       string `json:"ip"`
	Port     int    `json:"port"`
	Trusted  bool   `json:"trusted"`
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
	Status     string  `json:"status"` // "waiting", "sending", "receiving"
	PeerName   string  `json:"peerName"`
	FileName   string  `json:"fileName"`
	FileIndex  int     `json:"fileIndex"`
	FileTotal  int     `json:"fileTotal"`
	BytesDone  int64   `json:"bytesDone"`
	BytesTotal int64   `json:"bytesTotal"`
	SpeedMBps  float64 `json:"speedMBps"`
}

type TransferRequestPayload struct {
	SenderID    string `json:"senderId"`
	SenderName  string `json:"senderName"`
	Type        string `json:"type"` // "file" or "text"
	FileName    string `json:"fileName,omitempty"`
	FileCount   int    `json:"fileCount,omitempty"`
	TotalSize   int64  `json:"totalSize,omitempty"`
	TextLength  int    `json:"textLength,omitempty"`
	TextPreview string `json:"textPreview,omitempty"`
}

type PendingRequest struct {
	ID          string `json:"id"`
	SenderID    string `json:"senderId"`
	SenderName  string `json:"senderName"`
	Type        string `json:"type"`
	FileName    string `json:"fileName,omitempty"`
	FileCount   int    `json:"fileCount,omitempty"`
	TotalSize   int64  `json:"totalSize,omitempty"`
	TextLength  int    `json:"textLength,omitempty"`
	TextPreview string `json:"textPreview,omitempty"`
	decisionCh  chan bool
}

type AppState struct {
	mu             sync.Mutex
	config         Config
	lanPort        int
	downloadsDir   string
	peers          map[string]*Peer
	lastReplyTo    map[string]int64
	received       []ReceivedItem
	transfer       TransferState
	pending        []*PendingRequest
	approvedTokens map[string]time.Time
	lastPoll       atomic.Int64
	hasPolled      atomic.Bool
}

var app = &AppState{
	peers:          make(map[string]*Peer),
	lastReplyTo:    make(map[string]int64),
	approvedTokens: make(map[string]time.Time),
}

func main() {
	app.downloadsDir = getDownloadsDir()
	_ = os.MkdirAll(app.downloadsDir, 0755)
	app.config = loadOrCreateConfig()

	go ensureInstalledShortcut()

	lanLn, lanPort := startLANServer()
	app.lanPort = lanPort
	defer lanLn.Close()

	go startUDPListener()
	go startUDPBroadcaster()
	go startPeerCleaner()

	uiPort := startUIServer()
	appURL := fmt.Sprintf("http://127.0.0.1:%d", uiPort)
	openAppWindow(appURL)

	for {
		time.Sleep(2 * time.Second)
		if app.hasPolled.Load() && time.Since(time.Unix(app.lastPoll.Load(), 0)) > 10*time.Second {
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
			if cfg.TrustedPeers == nil {
				cfg.TrustedPeers = make(map[string]bool)
			}
			return cfg
		}
	}
	cfg := Config{
		ID:           generateID(),
		Name:         defaultDeviceName(),
		NameSet:      false,
		TrustedPeers: make(map[string]bool),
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

func ensureInstalledShortcut() {
	if runtime.GOOS != "windows" {
		return
	}
	exePath, err := os.Executable()
	if err != nil {
		return
	}
	exePath, _ = filepath.Abs(exePath)

	localAppData := os.Getenv("LOCALAPPDATA")
	appData := os.Getenv("APPDATA")
	if localAppData == "" || appData == "" {
		return
	}

	installDir := filepath.Join(localAppData, "SwiftDrop")
	installExe := filepath.Join(installDir, "SwiftDrop.exe")
	_ = os.MkdirAll(installDir, 0755)

	targetExe := exePath
	if !strings.EqualFold(filepath.Clean(exePath), filepath.Clean(installExe)) {
		if copyFileExact(exePath, installExe) == nil {
			targetExe = installExe
		} else if _, err := os.Stat(installExe); err == nil {
			targetExe = installExe
		}
	} else {
		targetExe = installExe
	}

	shortcutPath := filepath.Join(appData, "Microsoft", "Windows", "Start Menu", "Programs", "SwiftDrop.lnk")
	escPS := func(s string) string { return strings.ReplaceAll(s, "'", "''") }
	psScript := fmt.Sprintf(
		`$s=(New-Object -COM WScript.Shell).CreateShortcut('%s');$s.TargetPath='%s';$s.WorkingDirectory='%s';$s.IconLocation='%s,0';$s.Description='SwiftDrop Local File & Text Transfer';$s.Save()`,
		escPS(shortcutPath), escPS(targetExe), escPS(filepath.Dir(targetExe)), escPS(targetExe),
	)
	cmd := exec.Command("powershell", "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden", "-Command", psScript)
	cmd.SysProcAttr = &syscall.SysProcAttr{HideWindow: true}
	_ = cmd.Run()
}

func copyFileExact(src, dst string) error {
	in, err := os.Open(src)
	if err != nil {
		return err
	}
	defer in.Close()

	tmp := dst + ".new"
	out, err := os.Create(tmp)
	if err != nil {
		return err
	}
	_, err = io.Copy(out, in)
	closeErr := out.Close()
	if err != nil || closeErr != nil {
		_ = os.Remove(tmp)
		if err != nil {
			return err
		}
		return closeErr
	}
	return os.Rename(tmp, dst)
}

func openFileWindows(path string) {
	if runtime.GOOS != "windows" || path == "" {
		return
	}
	procAllowSetForegroundWindow.Call(^uintptr(0))
	verb, _ := syscall.UTF16PtrFromString("open")
	filePtr, _ := syscall.UTF16PtrFromString(path)
	procShellExecuteW.Call(0, uintptr(unsafe.Pointer(verb)), uintptr(unsafe.Pointer(filePtr)), 0, 0, 1)
}

func showInFolderWindows(path string) {
	if runtime.GOOS != "windows" {
		return
	}
	if path == "" {
		path = app.downloadsDir
	}
	procAllowSetForegroundWindow.Call(^uintptr(0))

	cmd := exec.Command("explorer.exe")
	if info, err := os.Stat(path); err == nil && !info.IsDir() {
		cmd.SysProcAttr = &syscall.SysProcAttr{
			CmdLine: fmt.Sprintf(`explorer.exe /select,"%s"`, path),
		}
	} else {
		cmd.SysProcAttr = &syscall.SysProcAttr{
			CmdLine: fmt.Sprintf(`explorer.exe "%s"`, path),
		}
	}
	_ = cmd.Start()

	folderName := filepath.Base(filepath.Dir(path))
	if info, err := os.Stat(path); err == nil && info.IsDir() {
		folderName = filepath.Base(path)
	}
	go bringExplorerToFront(folderName)
}

func bringExplorerToFront(folderHint string) {
	hintLower := strings.ToLower(folderHint)
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		time.Sleep(180 * time.Millisecond)
		var targetHwnd uintptr
		cb := syscall.NewCallback(func(hwnd uintptr, lparam uintptr) uintptr {
			vis, _, _ := procIsWindowVisible.Call(hwnd)
			if vis == 0 {
				return 1
			}
			var cls [128]uint16
			n, _, _ := procGetClassNameW.Call(hwnd, uintptr(unsafe.Pointer(&cls[0])), uintptr(len(cls)))
			if n == 0 || syscall.UTF16ToString(cls[:n]) != "CabinetWClass" {
				return 1
			}
			var title [256]uint16
			tn, _, _ := procGetWindowTextW.Call(hwnd, uintptr(unsafe.Pointer(&title[0])), uintptr(len(title)))
			titleStr := strings.ToLower(syscall.UTF16ToString(title[:tn]))
			if hintLower == "" || strings.Contains(titleStr, hintLower) {
				targetHwnd = hwnd
				return 0
			}
			if targetHwnd == 0 {
				targetHwnd = hwnd
			}
			return 1
		})
		procEnumWindows.Call(cb, 0)
		if targetHwnd != 0 {
			forceForegroundWindow(targetHwnd)
			return
		}
	}
}

func forceForegroundWindow(hwnd uintptr) {
	procAllowSetForegroundWindow.Call(^uintptr(0))
	fg, _, _ := procGetForegroundWindow.Call()
	fgThread, _, _ := procGetWindowThreadProcessId.Call(fg, 0)
	myThread, _, _ := procGetCurrentThreadId.Call()
	attached := false
	if fgThread != 0 && fgThread != myThread {
		r, _, _ := procAttachThreadInput.Call(myThread, fgThread, 1)
		attached = r != 0
	}
	iconic, _, _ := procIsIconic.Call(hwnd)
	if iconic != 0 {
		procShowWindow.Call(hwnd, 9) // SW_RESTORE
	} else {
		procShowWindow.Call(hwnd, 5) // SW_SHOW
	}
	procBringWindowToTop.Call(hwnd)
	procSetForegroundWindow.Call(hwnd)
	if attached {
		procAttachThreadInput.Call(myThread, fgThread, 0)
	}
}

func startLANServer() (net.Listener, int) {
	mux := http.NewServeMux()
	mux.HandleFunc("/request", handleIncomingRequest)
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

func isAuthorizedTransfer(senderID, token string) bool {
	app.mu.Lock()
	defer app.mu.Unlock()
	if senderID != "" && app.config.TrustedPeers[senderID] {
		return true
	}
	if token != "" {
		if exp, ok := app.approvedTokens[token]; ok && time.Now().Before(exp) {
			return true
		}
	}
	return false
}

func issueTokenLocked() string {
	tok := generateID() + generateID()
	app.approvedTokens[tok] = time.Now().Add(15 * time.Minute)
	now := time.Now()
	for k, exp := range app.approvedTokens {
		if now.After(exp) {
			delete(app.approvedTokens, k)
		}
	}
	return tok
}

func handleIncomingRequest(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, "Method not allowed", http.StatusMethodNotAllowed)
		return
	}
	var payload TransferRequestPayload
	if json.NewDecoder(io.LimitReader(r.Body, 64*1024)).Decode(&payload) != nil {
		http.Error(w, "Invalid request", http.StatusBadRequest)
		return
	}

	app.mu.Lock()
	if payload.SenderID != "" && app.config.TrustedPeers[payload.SenderID] {
		tok := issueTokenLocked()
		app.mu.Unlock()
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(map[string]any{"accepted": true, "token": tok})
		return
	}

	req := &PendingRequest{
		ID:          generateID(),
		SenderID:    payload.SenderID,
		SenderName:  payload.SenderName,
		Type:        payload.Type,
		FileName:    payload.FileName,
		FileCount:   payload.FileCount,
		TotalSize:   payload.TotalSize,
		TextLength:  payload.TextLength,
		TextPreview: payload.TextPreview,
		decisionCh:  make(chan bool, 1),
	}
	if strings.TrimSpace(req.SenderName) == "" {
		req.SenderName = "Unknown Device"
	}
	app.pending = append(app.pending, req)
	app.mu.Unlock()

	accepted := false
	select {
	case accepted = <-req.decisionCh:
	case <-time.After(60 * time.Second):
		accepted = false
	case <-r.Context().Done():
		accepted = false
	}

	app.mu.Lock()
	filtered := app.pending[:0]
	for _, p := range app.pending {
		if p.ID != req.ID {
			filtered = append(filtered, p)
		}
	}
	app.pending = filtered
	tok := ""
	if accepted {
		tok = issueTokenLocked()
	}
	app.mu.Unlock()

	w.Header().Set("Content-Type", "application/json")
	_ = json.NewEncoder(w).Encode(map[string]any{"accepted": accepted, "token": tok})
}

func handleReceiveText(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, "Method not allowed", http.StatusMethodNotAllowed)
		return
	}
	senderID := r.Header.Get("X-Sender-Id")
	token := r.Header.Get("X-Transfer-Token")
	if !isAuthorizedTransfer(senderID, token) {
		http.Error(w, "Transfer not accepted", http.StatusForbidden)
		return
	}
	sender, _ := url.QueryUnescape(r.Header.Get("X-Sender-Name"))
	if strings.TrimSpace(sender) == "" {
		sender = "Unknown Device"
	}
	// Unlimited text size
	body, err := io.ReadAll(r.Body)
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
	if len(app.received) > 60 {
		app.received = app.received[:60]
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
	senderID := r.Header.Get("X-Sender-Id")
	token := r.Header.Get("X-Transfer-Token")
	if !isAuthorizedTransfer(senderID, token) {
		http.Error(w, "Transfer not accepted", http.StatusForbidden)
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
	fileIdx, _ := strconv.Atoi(r.Header.Get("X-File-Index"))
	fileTot, _ := strconv.Atoi(r.Header.Get("X-File-Total"))

	_ = os.MkdirAll(app.downloadsDir, 0755)
	destPath := uniqueFilePath(app.downloadsDir, fileName)
	out, err := os.Create(destPath)
	if err != nil {
		http.Error(w, "Cannot create file", http.StatusInternalServerError)
		return
	}

	expectedSize := r.ContentLength
	app.mu.Lock()
	app.transfer = TransferState{
		Active:     true,
		Status:     "receiving",
		PeerName:   sender,
		FileName:   filepath.Base(destPath),
		FileIndex:  fileIdx,
		FileTotal:  fileTot,
		BytesTotal: expectedSize,
	}
	app.mu.Unlock()

	pr := &progressReader{
		r:         r.Body,
		total:     expectedSize,
		startTime: time.Now(),
		onUpdate: func(done int64, speed float64) {
			app.mu.Lock()
			app.transfer.BytesDone = done
			app.transfer.SpeedMBps = speed
			app.mu.Unlock()
		},
	}

	written, copyErr := io.Copy(out, pr)
	syncErr := out.Sync()
	closeErr := out.Close()

	app.mu.Lock()
	app.transfer = TransferState{Active: false}
	app.mu.Unlock()

	if copyErr != nil || syncErr != nil || closeErr != nil || (expectedSize >= 0 && written != expectedSize) {
		_ = os.Remove(destPath)
		http.Error(w, "Incomplete or corrupted file transfer", http.StatusBadRequest)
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
	if len(app.received) > 60 {
		app.received = app.received[:60]
	}
	app.mu.Unlock()

	w.WriteHeader(http.StatusOK)
	_, _ = w.Write([]byte("OK"))
}

func makeBeaconBytes(isReply bool) []byte {
	app.mu.Lock()
	payload, _ := json.Marshal(Beacon{
		App:   "swiftdrop",
		ID:    app.config.ID,
		Name:  app.config.Name,
		Type:  "pc",
		Port:  app.lanPort,
		Reply: isReply,
	})
	app.mu.Unlock()
	return payload
}

func sendDiscoveryBurst() {
	conn, err := net.ListenUDP("udp4", &net.UDPAddr{Port: 0})
	if err != nil {
		return
	}
	defer conn.Close()
	for i := 0; i < 3; i++ {
		payload := makeBeaconBytes(false)
		for _, target := range getBroadcastTargets() {
			if ip := net.ParseIP(target); ip != nil {
				_, _ = conn.WriteToUDP(payload, &net.UDPAddr{IP: ip, Port: discoveryPort})
			}
		}
		if i < 2 {
			time.Sleep(250 * time.Millisecond)
		}
	}
}

func sendDirectReply(ip net.IP) {
	conn, err := net.ListenUDP("udp4", &net.UDPAddr{Port: 0})
	if err != nil {
		return
	}
	defer conn.Close()
	payload := makeBeaconBytes(true)
	_, _ = conn.WriteToUDP(payload, &net.UDPAddr{IP: ip, Port: discoveryPort})
}

func startUDPListener() {
	for {
		addr := &net.UDPAddr{Port: discoveryPort}
		conn, err := net.ListenUDP("udp4", addr)
		if err != nil {
			time.Sleep(2 * time.Second)
			continue
		}
		buf := make([]byte, 2048)
		for {
			n, remote, err := conn.ReadFromUDP(buf)
			if err != nil {
				break
			}
			var b Beacon
			if json.Unmarshal(buf[:n], &b) != nil || b.App != "swiftdrop" || b.ID == "" {
				continue
			}
			now := time.Now().Unix()
			shouldReply := false
			app.mu.Lock()
			if b.ID != app.config.ID {
				_, existed := app.peers[b.ID]
				app.peers[b.ID] = &Peer{
					ID:       b.ID,
					Name:     b.Name,
					Type:     b.Type,
					IP:       remote.IP.String(),
					Port:     b.Port,
					Trusted:  app.config.TrustedPeers[b.ID],
					LastSeen: now,
				}
				if !b.Reply && (!existed || now-app.lastReplyTo[b.ID] >= 3) {
					app.lastReplyTo[b.ID] = now
					shouldReply = true
				}
			}
			app.mu.Unlock()
			if shouldReply {
				go sendDirectReply(remote.IP)
			}
		}
		_ = conn.Close()
		time.Sleep(500 * time.Millisecond)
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
	for {
		conn, err := net.ListenUDP("udp4", &net.UDPAddr{Port: 0})
		if err != nil {
			time.Sleep(1500 * time.Millisecond)
			continue
		}
		for {
			payload := makeBeaconBytes(false)
			okAny := false
			for _, target := range getBroadcastTargets() {
				if ip := net.ParseIP(target); ip != nil {
					if _, err := conn.WriteToUDP(payload, &net.UDPAddr{IP: ip, Port: discoveryPort}); err == nil {
						okAny = true
					}
				}
			}
			time.Sleep(1200 * time.Millisecond)
			if !okAny {
				break
			}
		}
		_ = conn.Close()
	}
}

func startPeerCleaner() {
	for {
		time.Sleep(2 * time.Second)
		cutoff := time.Now().Unix() - 5
		app.mu.Lock()
		for id, p := range app.peers {
			if p.LastSeen < cutoff {
				delete(app.peers, id)
			}
		}
		app.mu.Unlock()
	}
}

func requestPeerPermission(ip string, port int, payload TransferRequestPayload) (bool, string, error) {
	raw, _ := json.Marshal(payload)
	req, err := http.NewRequest(http.MethodPost, fmt.Sprintf("http://%s:%d/request", ip, port), bytes.NewReader(raw))
	if err != nil {
		return false, "", err
	}
	req.Header.Set("Content-Type", "application/json")
	client := &http.Client{Timeout: 65 * time.Second}
	resp, err := client.Do(req)
	if err != nil {
		return false, "", err
	}
	defer resp.Body.Close()
	var res struct {
		Accepted bool   `json:"accepted"`
		Token    string `json:"token"`
	}
	if json.NewDecoder(resp.Body).Decode(&res) != nil {
		return false, "", fmt.Errorf("invalid response")
	}
	return res.Accepted, res.Token, nil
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
			p.Trusted = app.config.TrustedPeers[p.ID]
			peers = append(peers, *p)
		}
		sort.Slice(peers, func(i, j int) bool {
			if peers[i].Name == peers[j].Name {
				return peers[i].ID < peers[j].ID
			}
			return strings.ToLower(peers[i].Name) < strings.ToLower(peers[j].Name)
		})

		var pendingReq *PendingRequest
		if len(app.pending) > 0 {
			pendingReq = app.pending[0]
		}

		resp := map[string]any{
			"myId":           app.config.ID,
			"myName":         app.config.Name,
			"nameSet":        app.config.NameSet,
			"localIPs":       getLocalIPs(),
			"peers":          peers,
			"received":       app.received,
			"transfer":       app.transfer,
			"pendingRequest": pendingReq,
			"downloadsDir":   app.downloadsDir,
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
		go sendDiscoveryBurst()
		w.WriteHeader(http.StatusOK)
	})

	mux.HandleFunc("/api/refresh", func(w http.ResponseWriter, r *http.Request) {
		go sendDiscoveryBurst()
		w.WriteHeader(http.StatusOK)
	})

	mux.HandleFunc("/api/trust-peer", func(w http.ResponseWriter, r *http.Request) {
		var body struct {
			PeerID  string `json:"peerId"`
			Trusted bool   `json:"trusted"`
		}
		if json.NewDecoder(r.Body).Decode(&body) != nil || body.PeerID == "" {
			http.Error(w, "Invalid request", http.StatusBadRequest)
			return
		}
		app.mu.Lock()
		if app.config.TrustedPeers == nil {
			app.config.TrustedPeers = make(map[string]bool)
		}
		if body.Trusted {
			app.config.TrustedPeers[body.PeerID] = true
		} else {
			delete(app.config.TrustedPeers, body.PeerID)
		}
		saveConfig(app.config)
		app.mu.Unlock()
		w.WriteHeader(http.StatusOK)
	})

	mux.HandleFunc("/api/respond-request", func(w http.ResponseWriter, r *http.Request) {
		var body struct {
			ID          string `json:"id"`
			Accept      bool   `json:"accept"`
			AlwaysTrust bool   `json:"alwaysTrust"`
		}
		if json.NewDecoder(r.Body).Decode(&body) != nil || body.ID == "" {
			http.Error(w, "Bad request", http.StatusBadRequest)
			return
		}
		app.mu.Lock()
		for _, p := range app.pending {
			if p.ID == body.ID {
				if body.Accept && body.AlwaysTrust && p.SenderID != "" {
					if app.config.TrustedPeers == nil {
						app.config.TrustedPeers = make(map[string]bool)
					}
					app.config.TrustedPeers[p.SenderID] = true
					saveConfig(app.config)
				}
				select {
				case p.decisionCh <- body.Accept:
				default:
				}
				break
			}
		}
		app.mu.Unlock()
		w.WriteHeader(http.StatusOK)
	})

	mux.HandleFunc("/api/request-transfer", func(w http.ResponseWriter, r *http.Request) {
		var body struct {
			IP        string `json:"ip"`
			Port      int    `json:"port"`
			PeerName  string `json:"peerName"`
			Type      string `json:"type"`
			FileName  string `json:"fileName"`
			FileCount int    `json:"fileCount"`
			TotalSize int64  `json:"totalSize"`
		}
		if json.NewDecoder(r.Body).Decode(&body) != nil || body.IP == "" {
			http.Error(w, "Bad request", http.StatusBadRequest)
			return
		}
		app.mu.Lock()
		myID, myName := app.config.ID, app.config.Name
		app.transfer = TransferState{
			Active:    true,
			Status:    "waiting",
			PeerName:  body.PeerName,
			FileName:  body.FileName,
			FileTotal: body.FileCount,
		}
		app.mu.Unlock()

		accepted, token, err := requestPeerPermission(body.IP, body.Port, TransferRequestPayload{
			SenderID:   myID,
			SenderName: myName,
			Type:       body.Type,
			FileName:   body.FileName,
			FileCount:  body.FileCount,
			TotalSize:  body.TotalSize,
		})

		if err != nil || !accepted {
			app.mu.Lock()
			app.transfer = TransferState{Active: false}
			app.mu.Unlock()
		}
		if err != nil {
			http.Error(w, "Could not reach device", http.StatusBadGateway)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(map[string]any{"accepted": accepted, "token": token})
	})

	mux.HandleFunc("/api/send-text", func(w http.ResponseWriter, r *http.Request) {
		var body struct {
			IP       string `json:"ip"`
			Port     int    `json:"port"`
			PeerName string `json:"peerName"`
			Text     string `json:"text"`
		}
		if json.NewDecoder(r.Body).Decode(&body) != nil || body.IP == "" {
			http.Error(w, "Bad request", http.StatusBadRequest)
			return
		}
		app.mu.Lock()
		myID, myName := app.config.ID, app.config.Name
		app.transfer = TransferState{
			Active:   true,
			Status:   "waiting",
			PeerName: body.PeerName,
			FileName: "Text message",
		}
		app.mu.Unlock()

		preview := body.Text
		if len([]rune(preview)) > 160 {
			preview = string([]rune(preview)[:160]) + "..."
		}
		accepted, token, err := requestPeerPermission(body.IP, body.Port, TransferRequestPayload{
			SenderID:    myID,
			SenderName:  myName,
			Type:        "text",
			TextLength:  len([]rune(body.Text)),
			TextPreview: preview,
		})
		if err != nil {
			app.mu.Lock()
			app.transfer = TransferState{Active: false}
			app.mu.Unlock()
			http.Error(w, "Could not reach device", http.StatusBadGateway)
			return
		}
		if !accepted {
			app.mu.Lock()
			app.transfer = TransferState{Active: false}
			app.mu.Unlock()
			http.Error(w, "Declined", http.StatusForbidden)
			return
		}

		req, err := http.NewRequest(http.MethodPost, fmt.Sprintf("http://%s:%d/text", body.IP, body.Port), strings.NewReader(body.Text))
		if err != nil {
			app.mu.Lock()
			app.transfer = TransferState{Active: false}
			app.mu.Unlock()
			http.Error(w, err.Error(), http.StatusInternalServerError)
			return
		}
		req.Header.Set("Content-Type", "text/plain; charset=utf-8")
		req.Header.Set("X-Sender-Id", myID)
		req.Header.Set("X-Sender-Name", url.QueryEscape(myName))
		req.Header.Set("X-Transfer-Token", token)

		client := &http.Client{}
		resp, err := client.Do(req)
		app.mu.Lock()
		app.transfer = TransferState{Active: false}
		app.mu.Unlock()
		if err != nil || resp.StatusCode >= 300 {
			if resp != nil {
				_ = resp.Body.Close()
			}
			http.Error(w, "Failed to send text", http.StatusBadGateway)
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
		token := r.Header.Get("X-Transfer-Token")
		fileIdx, _ := strconv.Atoi(r.Header.Get("X-File-Index"))
		fileTot, _ := strconv.Atoi(r.Header.Get("X-File-Total"))
		if targetIP == "" || targetPort == 0 || fileName == "" {
			http.Error(w, "Missing transfer headers", http.StatusBadRequest)
			return
		}

		app.mu.Lock()
		myID, myName := app.config.ID, app.config.Name
		app.transfer = TransferState{
			Active:     true,
			Status:     "sending",
			PeerName:   targetName,
			FileName:   fileName,
			FileIndex:  fileIdx,
			FileTotal:  fileTot,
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
		req.Header.Set("X-Sender-Id", myID)
		req.Header.Set("X-Sender-Name", url.QueryEscape(myName))
		req.Header.Set("X-File-Name", url.QueryEscape(fileName))
		req.Header.Set("X-Transfer-Token", token)
		req.Header.Set("X-File-Index", strconv.Itoa(fileIdx))
		req.Header.Set("X-File-Total", strconv.Itoa(fileTot))

		client := &http.Client{}
		resp, err := client.Do(req)

		app.mu.Lock()
		app.transfer = TransferState{Active: false}
		app.mu.Unlock()

		if err != nil || resp.StatusCode >= 300 {
			if resp != nil {
				_ = resp.Body.Close()
			}
			http.Error(w, "Failed to send file", http.StatusBadGateway)
			return
		}
		_ = resp.Body.Close()
		w.WriteHeader(http.StatusOK)
	})

	mux.HandleFunc("/api/open-file", func(w http.ResponseWriter, r *http.Request) {
		var body struct {
			Path string `json:"path"`
		}
		if json.NewDecoder(r.Body).Decode(&body) == nil && body.Path != "" {
			openFileWindows(body.Path)
		}
		w.WriteHeader(http.StatusOK)
	})

	mux.HandleFunc("/api/show-in-folder", func(w http.ResponseWriter, r *http.Request) {
		var body struct {
			Path string `json:"path"`
		}
		_ = json.NewDecoder(r.Body).Decode(&body)
		_ = os.MkdirAll(app.downloadsDir, 0755)
		showInFolderWindows(body.Path)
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
			cmd := exec.Command(b, "--app="+appURL, "--window-size=940,700", "--user-data-dir="+profileDir)
			if cmd.Start() == nil {
				return
			}
		}
	}
	_ = exec.Command("rundll32", "url.dll,FileProtocolHandler", appURL).Start()
}
