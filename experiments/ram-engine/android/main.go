// Validation executable: generated local fixture or bundled licensed movie metadata.
package main

import (
    "context"
    "fmt"
    "io"
    "log"
    "net"
    "net/http"
    "os"
    "runtime"
    "runtime/debug"
    "strings"
    "time"

    "github.com/anacrolix/torrent"
    "github.com/anacrolix/torrent/bencode"
    "github.com/anacrolix/torrent/metainfo"
    "github.com/anacrolix/torrent/storage"
    "server/settings"
    "server/torr/storage/torrstor"
)

const pieceSize = 512 << 10
const budget = 32 << 20

type localSeed struct { f *os.File; size int64 }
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

func newClient(dir string, backing storage.ClientImpl, seeding, remote bool) (*torrent.Client,error) {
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
    if remote {
        c.SetListenAddr("0.0.0.0:0")
        c.NoDHT = false
        c.DisableTrackers = false
        c.DisablePEX = false
        c.DisableUTP = false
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

func main() {
    if len(os.Args) != 3 && (len(os.Args) != 4 || os.Args[3] != "remote") { log.Fatal("expected fixture or licensed metainfo, private directory, optional remote") }
    remote := len(os.Args) == 4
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
    if remote {
        meta, err = metainfo.LoadFromFile(fixture)
        if err != nil { log.Fatal(err) }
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
        seeder, err = newClient(dir, localSeed{f,stat.Size()}, true, false)
        if err != nil { log.Fatal(err) }
        defer seeder.Close()
        seed, e := seeder.AddTorrent(meta)
        if e != nil { log.Fatal(e) }
        if seed.BytesCompleted() != stat.Size() { log.Fatal("fixture seeder incomplete") }
    }

    stor := torrstor.NewStorage(budget)
    client, err := newClient(dir, stor, false, remote)
    if err != nil { log.Fatal(err) }
    defer client.Close()
    tor, err := client.AddTorrent(meta)
    if err != nil { log.Fatal(err) }
    cache := stor.GetCache(tor.InfoHash())
    if cache == nil { log.Fatal("missing RAM cache") }
    cache.SetTorrent(tor)
    if !remote { tor.AddPeers([]torrent.Peer{{IP:net.IPv4(127,0,0,1),Port:seeder.LocalPort()}}) }
    var media *torrent.File
    for _, f := range tor.Files() {
        name := strings.ToLower(f.Path())
        if !(strings.HasSuffix(name,".mp4") || strings.HasSuffix(name,".mkv") || strings.HasSuffix(name,".mov") || strings.HasSuffix(name,".m4v")) { continue }
        if media == nil || f.Length() > media.Length() { media = f }
    }
    if media == nil { log.Fatal("no compatible video in test metadata") }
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
        tick := time.NewTicker(time.Second)
        defer tick.Stop()
        for range tick.C {
            used := cache.BambiAllocatedBytes()
            if used > peak { peak = used }
            var m runtime.MemStats
            runtime.ReadMemStats(&m)
            fmt.Printf("METRICS cache=%d peak=%d heap=%d peers=%d\n", used,peak,m.HeapAlloc,tor.Stats().ActivePeers)
            if used > 112<<20 || m.HeapAlloc > 224<<20 {
                fmt.Println("FAIL memory safety limit")
                os.Exit(3)
            }
        }
    }()
    if remote {
        // Wait for actual verified pieces before triggering the player startup timeout.
        ctx, cancel := context.WithTimeout(context.Background(), 100*time.Second)
        reader := cache.NewReader(media)
        if reader == nil { log.Fatal("reader unavailable") }
        reader.SetContext(ctx)
        reader.SetReadahead(4 << 20)
        _, err = io.CopyN(io.Discard, reader, 2<<20)
        cache.CloseReader(reader)
        cancel()
        if err != nil { fmt.Println("FAIL no remote data within 100 seconds"); log.Fatal(err) }
    }
    fmt.Printf("READY http://%s/fixture.mp4\n",listener.Addr())
    server := &http.Server{Handler:mux,ReadHeaderTimeout:5*time.Second}
    log.Fatal(server.Serve(listener))
}
