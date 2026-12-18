// Validation executable: generated local fixture or bundled licensed movie metadata.
package main

import (
    "context"
    "encoding/binary"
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
    if len(os.Args) != 3 && (len(os.Args) != 4 || (os.Args[3] != "remote" && os.Args[3] != "stress")) { log.Fatal("expected fixture or licensed metainfo, private directory, optional remote/stress") }
    remote := len(os.Args) == 4 && os.Args[3] == "remote"
    stress := len(os.Args) == 4 && os.Args[3] == "stress"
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
        info, e := meta.UnmarshalInfo()
        if e != nil { log.Fatal("invalid torrent metadata") }
        if info.PieceLength < 16<<10 || info.PieceLength > 4<<20 || len(info.Pieces) == 0 || len(info.Pieces)%20 != 0 || len(info.Pieces)/20 > 150000 {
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
