// Validation executable: generated local fixture or bundled licensed movie metadata.
package main

import (
    "context"
    "encoding/binary"
    "errors"
    "expvar"
    "fmt"
    "io"
    "log"
    "net"
    "net/http"
    "os"
    "path/filepath"
    "runtime"
    "runtime/debug"
    "strings"
    "strconv"
    "time"

    "github.com/anacrolix/dht/v2"
    "github.com/anacrolix/torrent"
    "github.com/anacrolix/torrent/bencode"
    "github.com/anacrolix/torrent/metainfo"
    "github.com/anacrolix/torrent/storage"
    "server/settings"
    "server/torr/storage/torrstor"
)

const pieceSize = 512 << 10
const budget = 32 << 20

type localSeed struct { f io.ReaderAt; size int64 }
func (s localSeed) OpenTorrent(*metainfo.Info, metainfo.Hash) (storage.TorrentImpl, error) {
    return s, nil
}
func (s localSeed) Close() error { return nil }
func (s localSeed) Piece(p metainfo.Piece) storage.PieceImpl {
    start := int64(p.Index()) * pieceSize
    length := int64(pieceSize)
    if s.size-start < length { length = s.size-start }
    return seedPiece{io.NewSectionReader(s.f, start, length)}
}
type seedPiece struct { *io.SectionReader }
func (s seedPiece) WriteAt([]byte,int64) (int,error) { return 0, fmt.Errorf("read only") }
func (s seedPiece) MarkComplete() error { return nil }
func (s seedPiece) MarkNotComplete() error { return fmt.Errorf("fixture hash mismatch") }
func (s seedPiece) Completion() storage.Completion { return storage.Completion{Complete:true, Ok:true} }

// Read-only fragmented MP4 generated virtually from a small original test segment.
// Only the two timestamp fields change between fragments. No multi-GB disk file is created.
type virtualVideo struct {
    head, fragment []byte
    seq, timeoff, count int
    duration uint64
}
func (v *virtualVideo) size() int64 { return int64(len(v.head)) + int64(v.count)*int64(len(v.fragment)) }
func loadVirtual(dir string) (*virtualVideo,error) {
    var v virtualVideo
    var e error
    if v.head,e=os.ReadFile(filepath.Join(dir,"stress-init.mp4")); e!=nil { return nil,e }
    if v.fragment,e=os.ReadFile(filepath.Join(dir,"stress-fragment.mp4")); e!=nil { return nil,e }
    layout,e:=os.ReadFile(filepath.Join(dir,"stress-layout.txt"))
    if e!=nil { return nil,e }
    if n,e:=fmt.Sscan(string(layout),&v.seq,&v.timeoff,&v.count,&v.duration); n!=4 || e!=nil { return nil,fmt.Errorf("invalid stress layout") }
    if len(v.head)>1<<20 || len(v.fragment)>8<<20 || len(v.fragment)<64 ||
        v.seq<0 || v.seq>len(v.fragment)-4 || v.timeoff<0 || v.timeoff>len(v.fragment)-8 ||
        v.count!=900 || v.duration!=180000 || v.size()<2<<30 || v.size()>5<<30 {
        return nil,fmt.Errorf("invalid stress sample")
    }
    return &v,nil
}
func overlapPatch(dst []byte, off, pos int, patch []byte) {
    start:=pos
    if off>start {start=off}
    end:=pos+len(patch)
    if off+len(dst)<end { end=off+len(dst) }
    if start<end { copy(dst[start-off:end-off],patch[start-pos:end-pos]) }
}
func (v *virtualVideo) ReadAt(p []byte, off int64) (int,error) {
    if off<0 { return 0,fmt.Errorf("negative offset") }
    total:=0
    for len(p)>0 && off<v.size() {
        if off<int64(len(v.head)) {
            n:=copy(p,v.head[int(off):]); total+=n; off+=int64(n); p=p[n:];continue
        }
        offset:=off-int64(len(v.head))
        index:=offset/int64(len(v.fragment))
        local:=int(offset%int64(len(v.fragment)))
        n:=copy(p,v.fragment[local:])
        var seq [4]byte
        var stamp [8]byte
        binary.BigEndian.PutUint32(seq[:],uint32(index+1))
        binary.BigEndian.PutUint64(stamp[:],uint64(index)*v.duration)
        overlapPatch(p[:n],local,v.seq,seq[:])
        overlapPatch(p[:n],local,v.timeoff,stamp[:])
        total+=n;off+=int64(n);p=p[n:]
    }
    if len(p)>0 { return total,io.EOF }
    return total,nil
}

// Only open-catalog playback opts in. Cache bootstrap addresses, not torrent hashes,
// content, peers for individual swarms, or a persistent DHT identity.
const dhtHintLimit = 64
const dhtHintTTL = 20*time.Minute

func dhtHintPath(dir string) string {
    if _, err := os.Stat(filepath.Join(dir,"open-dht")); err != nil { return "" }
    return filepath.Join(filepath.Dir(dir),"open-dht-nodes.txt")
}

func publicDhtAddr(raw string) *net.UDPAddr {
    host, portString, err := net.SplitHostPort(raw)
    if err != nil { return nil }
    ip := net.ParseIP(host).To4()
    port, err := strconv.Atoi(portString)
    if err != nil || port<1 || port>65535 || ip==nil || !ip.IsGlobalUnicast() || ip.IsPrivate() ||
        ip.IsLoopback() || ip.IsLinkLocalUnicast() || ip[0]==0 || ip[0]>=224 ||
        (ip[0]==100 && ip[1]>=64 && ip[1]<=127) { return nil }
    return &net.UDPAddr{IP:ip,Port:port}
}

func readDhtHints(path string, now time.Time) []dht.Addr {
    if path=="" { return nil }
    st, err := os.Stat(path)
    if err!=nil || st.Size()>4096 || now.Sub(st.ModTime())<0 || now.Sub(st.ModTime())>dhtHintTTL { return nil }
    raw, err := os.ReadFile(path)
    if err!=nil || len(raw)>4096 { return nil }
    seen := make(map[string]bool)
    var out []dht.Addr
    for _, line := range strings.Split(string(raw),"\n") {
        addr:=publicDhtAddr(line)
        if addr==nil || seen[addr.String()] { continue }
        seen[addr.String()]=true
        out=append(out,dht.NewAddr(addr))
        if len(out)==dhtHintLimit { break }
    }
    return out
}

func saveDhtHints(path string, addrs []string) int {
    if path=="" { return 0 }
    seen:=make(map[string]bool)
    var lines []string
    for _, raw:=range addrs {
        addr:=publicDhtAddr(raw)
        if addr==nil || seen[addr.String()] { continue }
        seen[addr.String()]=true
        lines=append(lines,addr.String())
        if len(lines)==dhtHintLimit { break }
    }
    if len(lines)==0 { return 0 }
    temp,err:=os.CreateTemp(filepath.Dir(path),".open-dht-*")
    if err!=nil { return 0 }
    defer os.Remove(temp.Name())
    _,err=temp.WriteString(strings.Join(lines,"\n")+"\n")
    closeErr:=temp.Close()
    if err!=nil || closeErr!=nil || os.Rename(temp.Name(),path)!=nil { return 0 }
    return len(lines)
}

func monitorDht(client *torrent.Client,path string) {
    tick:=time.NewTicker(5*time.Second)
    defer tick.Stop()
    count:=0
    for {
        select {
        case <-client.Closed(): return
        case <-tick.C:
            nodes, good:=0,0
            var addresses []string
            for _, srv:=range client.DhtServers() {
                if wrapper,ok:=srv.(torrent.AnacrolixDhtServerWrapper); ok {
                    stats:=wrapper.Server.Stats()
                    nodes+=stats.Nodes
                    good+=stats.GoodNodes
                    if stats.GoodNodes>0 && path!="" && count%3==0 {
                        for _, node:=range wrapper.Server.Nodes() { addresses=append(addresses,node.Addr.UDP().String()) }
                    }
                }
            }
            saved:=saveDhtHints(path,addresses)
            fmt.Printf("DHT_STATUS nodes=%d good=%d saved=%d\n",nodes,good,saved)
            count++
        }
    }
}

// Interoperability profile for openly licensed media: try a standard BitTorrent
// handshake first, retain the library's alternative obfuscated handshake support.
// This does not change the cache, rate limits, or number of connections.
func openConnectionProfile(c *torrent.ClientConfig) {
    c.PreferNoEncryption = true
    c.HandshakesTimeout = 8*time.Second
}

func newClient(dir string, backing storage.ClientImpl, seeding, remote bool, localProfile ...string) (*torrent.Client,error) {
    c := torrent.NewDefaultClientConfig()
    c.DefaultStorage = backing
    c.DataDir = dir
    c.SetListenAddr("127.0.0.1:0")
    c.NoDHT = true
    c.DisableTrackers = true
    c.DisablePEX = true
    c.DisableUTP = true
    c.DisableIPv6 = true
    c.NoDefaultPortForwarding = true
    if len(localProfile)>0 {
        switch localProfile[0] {
        case "magnet-local-utp":
            c.DisableTCP=true
            c.DisableUTP=false
            openConnectionProfile(c)
        case "magnet-local-plain":
            openConnectionProfile(c)
            if seeding { c.DisableEncryption=true }
        }
    }
    if remote {
        c.SetListenAddr("0.0.0.0:0")
        c.NoDHT = false
        c.DisableTrackers = false
        c.DisablePEX = false
        c.DisableUTP = false
        if dhtHintPath(dir)!="" { openConnectionProfile(c) }
        fmt.Printf("CONNECT_CONFIG handshakeMs=%d preferredPlain=%t\n",c.HandshakesTimeout.Milliseconds(),c.PreferNoEncryption)
        if hints:=readDhtHints(dhtHintPath(dir),time.Now()); len(hints)>0 {
            defaultStartingNodes:=c.DhtStartingNodes
            c.DhtStartingNodes=func(network string) dht.StartingNodesGetter {
                return func() ([]dht.Addr,error) {
                    // Retain the library's original bootstrap hosts as well as recent public addresses.
                    defaults,err:=defaultStartingNodes(network)()
                    if err!=nil { return hints,nil }
                    return append(append([]dht.Addr(nil),hints...),defaults...),nil
                }
            }
            fmt.Printf("DHT_REUSE count=%d\n",len(hints))
        }
    }
    c.EstablishedConnsPerTorrent = 16
    c.HalfOpenConnsPerTorrent = 8
    c.TotalHalfOpenConns = 8
    c.TorrentPeersHighWater = 100
    c.TorrentPeersLowWater = 16
    c.Seed = seeding
    c.NoUpload = !seeding
    return torrent.NewClient(c)
}

// Validate metadata before the RAM cache or piece table is constructed.
type guardedStorage struct { *torrstor.Storage }
func validInfo(info *metainfo.Info) bool {
    return info != nil && info.PieceLength >= 16<<10 && info.PieceLength <= 4<<20 &&
        len(info.Pieces) > 0 && len(info.Pieces)%20 == 0 && len(info.Pieces)/20 <= 150000 &&
        len(info.Files) <= 4096 && info.TotalLength() > 0
}
func (s guardedStorage) OpenTorrent(info *metainfo.Info, hash metainfo.Hash) (storage.TorrentImpl,error) {
    if !validInfo(info) { return nil, fmt.Errorf("unsupported metadata limits") }
    return s.Storage.OpenTorrent(info,hash)
}

func isVideo(f *torrent.File) bool {
    name := strings.ToLower(f.Path())
    return f.Length() > 0 && (strings.HasSuffix(name,".mp4") || strings.HasSuffix(name,".mkv") || strings.HasSuffix(name,".mov") || strings.HasSuffix(name,".m4v"))
}

// A matching bundled metadata file avoids waiting for the same info dictionary over P2P.
func magnetSpec(link string, known *metainfo.MetaInfo) (*torrent.TorrentSpec, bool, error) {
    spec, err := torrent.TorrentSpecFromMagnetURI(link)
    if err != nil { return nil, false, err }
    if known == nil || known.HashInfoBytes() != spec.InfoHash { return spec, false, nil }
    info, err := known.UnmarshalInfo()
    if err != nil || !validInfo(&info) { return spec, false, nil }
    verified := torrent.TorrentSpecFromMetaInfo(known)
    spec.InfoBytes = verified.InfoBytes
    spec.Trackers = append(spec.Trackers, verified.Trackers...)
    return spec, true, nil
}

// Read the pinned torrent library's counters rather than logging addresses,
// tracker URLs, peer IDs or full network errors.
func torrentCounter(name string) int64 {
    m,ok:=expvar.Get("torrent").(*expvar.Map)
    if !ok { return 0 }
    v,ok:=m.Get(name).(*expvar.Int)
    if !ok { return 0 }
    return v.Value()
}
func reportConnections() {
    var tcp,utp,candidates int64
    if m,ok:=expvar.Get("torrent").(*expvar.Map); ok {
        m.Do(func(kv expvar.KeyValue) {
            v,ok:=kv.Value.(*expvar.Int)
            if !ok { return }
            if strings.HasPrefix(kv.Key,"network dialed first: tcp") { tcp+=v.Value() }
            if strings.HasPrefix(kv.Key,"network dialed first: udp") || strings.HasPrefix(kv.Key,"network dialed first: utp") { utp+=v.Value() }
        })
    }
    if m,ok:=expvar.Get("peersAddedBySource").(*expvar.Map); ok {
        m.Do(func(kv expvar.KeyValue) { if v,ok:=kv.Value.(*expvar.Int); ok { candidates+=v.Value() } })
    }
    fmt.Printf("CONNECT_STATS candidates=%d dialOK=%d dialFailed=%d tcp=%d utp=%d handshakeOK=%d\n",
        candidates,torrentCounter("successful dials"),torrentCounter("unsuccessful dials"),tcp,utp,
        torrentCounter("initiated conn with preferred header obfuscation")+torrentCounter("initiated conn with fallback header obfuscation"))
}

func reportMetadata(tor *torrent.Torrent, start time.Time) {
    stats := tor.Stats()
    var m runtime.MemStats
    runtime.ReadMemStats(&m)
    fmt.Printf("DISCOVERY elapsed=%d active=%d pending=%d connecting=%d seeds=%d heap=%d\n",
        int(time.Since(start).Seconds()), stats.ActivePeers, stats.PendingPeers,
        stats.HalfOpenPeers, stats.ConnectedSeeders, m.HeapAlloc)
    reportConnections()
    if m.HeapAlloc > 224<<20 {
        fmt.Println("FAIL memory safety limit")
        os.Exit(3)
    }
}

func waitMetadata(tor *torrent.Torrent) bool {
    start := time.Now()
    deadline := time.NewTimer(60*time.Second)
    defer deadline.Stop()
    tick := time.NewTicker(5*time.Second)
    defer tick.Stop()
    reportMetadata(tor, start)
    for {
        select {
        case <-tor.GotInfo():
            fmt.Printf("METADATA_READY elapsed=%d\n", int(time.Since(start).Seconds()))
            return true
        case <-tick.C:
            reportMetadata(tor, start)
        case <-deadline.C:
            reportMetadata(tor, start)
            return false
        }
    }
}

// The required minimum uses the existing overall timeout. Additional prefill
// is opportunistic and never extends that deadline or the RAM cache budget.
type prefillReader interface {
    io.Reader
    SetContext(context.Context)
}

func boundedPrefill(ctx context.Context, reader prefillReader, length int64, extraWait time.Duration) (int64, error) {
    minimum := min(length, int64(2<<20))
    target := min(length, int64(6<<20))
    reader.SetContext(ctx)
    n, err := io.CopyN(io.Discard, reader, minimum)
    if err != nil || n == target || extraWait <= 0 { return n, err }
    extra, cancel := context.WithTimeout(ctx, extraWait)
    defer cancel()
    reader.SetContext(extra)
    added, err := io.CopyN(io.Discard, reader, target-n)
    if errors.Is(err, context.DeadlineExceeded) {
        // A slow source still gets its original startup opportunity.
        err = nil
    }
    return n+added, err
}

func main() {
    if len(os.Args) < 3 || len(os.Args) > 5 { log.Fatal("expected metadata, work directory and mode") }
    mode := ""
    if len(os.Args) >= 4 { mode = os.Args[3] }
    if mode != "" && mode != "remote" && mode != "stress" && mode != "magnet" && mode != "magnet-local" && mode != "magnet-local-known" && mode != "magnet-local-plain" && mode != "magnet-local-utp" { log.Fatal("invalid mode") }
    strictFile := len(os.Args) == 5
    fileIndex := -1
    if strictFile {
        if mode != "magnet" && mode != "magnet-local" && mode != "magnet-local-known" && mode != "magnet-local-plain" && mode != "magnet-local-utp" { log.Fatal("invalid file selection mode") }
        idx,e := strconv.Atoi(os.Args[4])
        if e != nil || idx < -1 || idx > 4095 { log.Fatal("invalid file selection") }
        fileIndex = idx
    }
    magnet := mode == "magnet"
    magnetLocal := mode == "magnet-local" || mode == "magnet-local-known" || mode == "magnet-local-plain" || mode == "magnet-local-utp"
    remote := mode == "remote" || magnet
    stress := mode == "stress"
    // A soft Go limit plus an independent emergency exit in the metrics loop.
    // Neither metric is a hard bound on the total Android process.
    debug.SetMemoryLimit(192 << 20)
    fixture, dir := os.Args[1], os.Args[2]
    settings.BTsets = &settings.BTSets{
        CacheSize: budget, ReaderReadAHead:70, ConnectionsLimit:16,
        UseDisk:false, ResponsiveMode:false,
    }
    var meta *metainfo.MetaInfo
    var seeder *torrent.Client
    var err error
    var magnetLink string
    if magnet {
        raw,e := os.ReadFile(fixture)
        if e != nil || len(raw)>16384 { log.Fatal("invalid magnet input") }
        magnetLink = strings.TrimSpace(string(raw))
        if _,e := metainfo.ParseMagnetUri(magnetLink); e != nil { log.Fatal("invalid v1 magnet") }
    } else if remote {
        meta, err = metainfo.LoadFromFile(fixture)
        if err != nil { log.Fatal(err) }
        info, e := meta.UnmarshalInfo()
        if e != nil { log.Fatal("invalid torrent metadata") }
        if !validInfo(&info) {
            fmt.Println("FAIL unsupported metadata")
            log.Fatal("unsupported torrent metadata limits")
        }
    } else if stress {
        virtual, e := loadVirtual(filepath.Dir(fixture))
        if e != nil { log.Fatal(e) }
        meta, e = metainfo.LoadFromFile(fixture)
        if e != nil { log.Fatal(e) }
        info,e:=meta.UnmarshalInfo()
        if e!=nil || info.Length!=virtual.size() || info.PieceLength!=pieceSize { log.Fatal("stress metadata mismatch") }
        seeder,err=newClient(dir,localSeed{virtual,virtual.size()},true,false)
        if err!=nil { log.Fatal(err) }
        defer seeder.Close()
        seed,e:=seeder.AddTorrent(meta)
        if e!=nil { log.Fatal(e) }
        if seed.BytesCompleted()!=virtual.size() { log.Fatal("stress seeder incomplete") }
    } else {
        f, e := os.Open(fixture)
        if e != nil { log.Fatal(e) }
        defer f.Close()
        stat, e := f.Stat()
        if e != nil { log.Fatal(e) }
        if stat.Size() < 1 { log.Fatal("empty fixture") }
        info := &metainfo.Info{PieceLength:pieceSize}
        if e = info.BuildFromFilePath(fixture); e != nil { log.Fatal(e) }
        raw, e := bencode.Marshal(info)
        if e != nil { log.Fatal(e) }
        meta = &metainfo.MetaInfo{InfoBytes:raw}
        seeder, err = newClient(dir, localSeed{f,stat.Size()}, true, false,mode)
        if err != nil { log.Fatal(err) }
        defer seeder.Close()
        seed, e := seeder.AddTorrent(meta)
        if e != nil { log.Fatal(e) }
        if seed.BytesCompleted() != stat.Size() { log.Fatal("fixture seeder incomplete") }
    }

    stor := torrstor.NewStorage(budget)
    client, err := newClient(dir, guardedStorage{stor}, false, remote,mode)
    if err != nil { log.Fatal(err) }
    defer client.Close()
    if remote { go monitorDht(client,dhtHintPath(dir)) }
    var tor *torrent.Torrent
    if magnet || magnetLocal {
        if magnetLocal { hash := meta.HashInfoBytes(); magnetLink = "magnet:?xt=urn:btih:" + hash.HexString() }
        var known *metainfo.MetaInfo
        if mode == "magnet-local-known" {
            known = meta
        } else if magnet {
            // Kotlin copies only bundled metadata for an exact, public open-catalog hash.
            path := filepath.Join(dir, "verified.torrent")
            if st, e := os.Stat(path); e == nil && st.Size() <= 4<<20 {
                known, _ = metainfo.LoadFromFile(path)
            }
        }
        spec, verified, e := magnetSpec(magnetLink, known)
        if e != nil { log.Fatal("invalid magnet") }
        trackers := 0
        for _, tier := range spec.Trackers { trackers += len(tier) }
        fmt.Printf("DISCOVERY_CONFIG trackers=%d dhtServers=%d\n", trackers, len(client.DhtServers()))
        tor,_,err = client.AddTorrentSpec(spec)
        if err != nil { log.Fatal("invalid magnet") }
        if magnetLocal { tor.AddPeers([]torrent.Peer{{IP:net.IPv4(127,0,0,1),Port:seeder.LocalPort()}}) }
        if verified { fmt.Println("METADATA_BUNDLED") }
        fmt.Println("WAIT_METADATA")
        if !waitMetadata(tor) {
            fmt.Println("FAIL no metadata within 60 seconds")
            log.Fatal("metadata timeout")
        }
        if !validInfo(tor.Info()) { fmt.Println("FAIL unsupported metadata"); log.Fatal("invalid metadata") }
    } else {
        tor,err = client.AddTorrent(meta)
        if err != nil { log.Fatal(err) }
    }
    cache := stor.GetCache(tor.InfoHash())
    if cache == nil { log.Fatal("missing RAM cache") }
    cache.SetTorrent(tor)
    if !remote && !magnetLocal { tor.AddPeers([]torrent.Peer{{IP:net.IPv4(127,0,0,1),Port:seeder.LocalPort()}}) }
    var media *torrent.File
    files := tor.Files()
    if strictFile && fileIndex >= 0 {
        if fileIndex >= len(files) || !isVideo(files[fileIndex]) {
            fmt.Println("FAIL file selection invalid")
            log.Fatal("requested file is not a compatible video")
        }
        media = files[fileIndex]
    } else {
        count := 0
        for _, f := range files {
            if !isVideo(f) { continue }
            count++
            if media == nil || f.Length() > media.Length() { media = f }
        }
        if strictFile && count != 1 {
            fmt.Println("FAIL file selection ambiguous")
            log.Fatal("catalog source did not identify one video")
        }
    }
    if media == nil || media.Length() <= 0 { fmt.Println("FAIL no compatible video"); log.Fatal("no compatible video in metadata") }
    fmt.Printf("SOURCE %s (%d MiB)\n", media.Path(), media.Length()>>20)
    mime := "video/mp4"
    if strings.HasSuffix(strings.ToLower(media.Path()),".mkv") { mime = "video/x-matroska" }

    listener, err := net.Listen("tcp4","127.0.0.1:0")
    if err != nil { log.Fatal(err) }
    defer listener.Close()
    mux := http.NewServeMux()
    mux.HandleFunc("/fixture.mp4", func(w http.ResponseWriter,req *http.Request) {
        if req.Method != http.MethodGet && req.Method != http.MethodHead {
            http.Error(w,"method not allowed",http.StatusMethodNotAllowed); return
        }
        reader := cache.NewReader(media)
        if reader == nil { http.Error(w,"reader unavailable",503); return }
        defer cache.CloseReader(reader)
        reader.SetContext(req.Context())
        reader.SetReadahead(4 << 20)
        w.Header().Set("Content-Type",mime)
        http.ServeContent(w,req,media.Path(),time.Unix(1,0),reader)
    })
    go func() {
        var peak int64
        var lastUseful int64
        lastSample := time.Now()
        tick := time.NewTicker(time.Second)
        defer tick.Stop()
        for range tick.C {
            used := cache.BambiAllocatedBytes()
            if used > peak { peak = used }
            var m runtime.MemStats
            runtime.ReadMemStats(&m)
            stats := tor.Stats()
            fmt.Printf("METRICS cache=%d peak=%d heap=%d peers=%d\n", used,peak,m.HeapAlloc,stats.ActivePeers)
            if elapsed := time.Since(lastSample); elapsed >= 5*time.Second {
                useful := stats.BytesReadUsefulData.Int64()
                rate := int64(float64(max(int64(0), useful-lastUseful))/elapsed.Seconds())
                fmt.Printf("TRANSFER rate=%d\n",rate)
                lastUseful, lastSample = useful, time.Now()
            }
            if used > 112<<20 || m.HeapAlloc > 224<<20 {
                fmt.Println("FAIL memory safety limit")
                os.Exit(3)
            }
        }
    }()
    if remote || magnetLocal {
        fmt.Println("WAIT_DATA")
        // Verified pieces only. A slower connection retains the previous 2 MiB
        // minimum; a faster one can prepare up to 6 MiB within eight extra seconds.
        ctx, cancel := context.WithTimeout(context.Background(), 100*time.Second)
        reader := cache.NewReader(media)
        if reader == nil { log.Fatal("reader unavailable") }
        reader.SetReadahead(4 << 20)
        buffered, err := boundedPrefill(ctx, reader, media.Length(), 8*time.Second)
        cache.CloseReader(reader)
        cancel()
        if err != nil { fmt.Println("FAIL no remote data within 100 seconds"); log.Fatal(err) }
        fmt.Printf("PREFILL bytes=%d\n",buffered)
    }
    reportConnections()
    fmt.Printf("READY http://%s/fixture.mp4\n",listener.Addr())
    server := &http.Server{Handler:mux,ReadHeaderTimeout:5*time.Second}
    log.Fatal(server.Serve(listener))
}
