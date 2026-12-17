package torrstor

// This test is injected into the pinned upstream cache package by CI.
// It uses only an invented byte sequence and two loopback peers.

import (
    "bytes"
    "crypto/sha1"
    "fmt"
    "io"
    "net"
    "net/http"
    "net/http/httptest"
    "testing"
    "time"

    "github.com/anacrolix/torrent"
    "github.com/anacrolix/torrent/bencode"
    "github.com/anacrolix/torrent/metainfo"
    "github.com/anacrolix/torrent/storage"
    "server/settings"
)

const (
    fixtureSize = 192 << 20
    fixturePieceSize = 512 << 10
    cacheBudget = 64 << 20
    cachePeakLimit = 112 << 20
)

func fillFixture(b []byte, offset int64) {
    for i := range b {
        x := uint64(offset + int64(i))
        b[i] = byte(x ^ (x >> 9) ^ (x >> 18) ^ (x >> 25))
    }
}

type fixtureSeed struct{}

func (fixtureSeed) OpenTorrent(*metainfo.Info, metainfo.Hash) (storage.TorrentImpl, error) {
    return fixtureSeedFile{}, nil
}
func (fixtureSeed) Close() error { return nil }

type fixtureSeedFile struct{}

func (fixtureSeedFile) Piece(p metainfo.Piece) storage.PieceImpl {
    return fixtureSeedPiece{offset: int64(p.Index()) * fixturePieceSize}
}
func (fixtureSeedFile) Close() error { return nil }

type fixtureSeedPiece struct{ offset int64 }

func (p fixtureSeedPiece) ReadAt(b []byte, off int64) (int, error) {
    if off < 0 || off >= fixturePieceSize {
        return 0, io.EOF
    }
    n := len(b)
    if int64(n) > fixturePieceSize-off {
        n = int(fixturePieceSize-off)
    }
    fillFixture(b[:n], p.offset+off)
    if n < len(b) {
        return n, io.EOF
    }
    return n, nil
}
func (fixtureSeedPiece) WriteAt([]byte, int64) (int, error) {
    return 0, fmt.Errorf("fixture is read-only")
}
func (fixtureSeedPiece) MarkComplete() error { return nil }
func (fixtureSeedPiece) MarkNotComplete() error {
    return fmt.Errorf("fixture hash mismatch")
}
func (fixtureSeedPiece) Completion() storage.Completion {
    return storage.Completion{Complete: true, Ok: true}
}

func loopbackClient(t *testing.T, backing storage.ClientImpl, seeding bool) *torrent.Client {
    t.Helper()
    cfg := torrent.NewDefaultClientConfig()
    cfg.DefaultStorage = backing
    cfg.DataDir = t.TempDir()
    cfg.SetListenAddr("127.0.0.1:0")
    cfg.NoDHT = true
    cfg.DisableTrackers = true
    cfg.DisablePEX = true
    cfg.DisableUTP = true
    cfg.DisableIPv6 = true
    cfg.NoDefaultPortForwarding = true
    cfg.Seed = seeding
    cfg.NoUpload = !seeding
    cl, err := torrent.NewClient(cfg)
    if err != nil {
        t.Fatal(err)
    }
    t.Cleanup(func() { cl.Close() })
    return cl
}

func TestBambiLoopbackRAMPlayback(t *testing.T) {
    previous := settings.BTsets
    settings.BTsets = &settings.BTSets{
        CacheSize: cacheBudget,
        ReaderReadAHead: 70,
        ConnectionsLimit: 16,
        UseDisk: false,
        ResponsiveMode: false,
    }
    t.Cleanup(func() { settings.BTsets = previous })

    info := &metainfo.Info{
        Name: "bambi-synthetic.bin",
        PieceLength: fixturePieceSize,
        Length: fixtureSize,
    }
    piece := make([]byte, fixturePieceSize)
    for off := int64(0); off < fixtureSize; off += fixturePieceSize {
        fillFixture(piece, off)
        sum := sha1.Sum(piece)
        info.Pieces = append(info.Pieces, sum[:]...)
    }
    infoBytes, err := bencode.Marshal(info)
    if err != nil {
        t.Fatal(err)
    }
    meta := &metainfo.MetaInfo{InfoBytes: infoBytes}

    seedClient := loopbackClient(t, fixtureSeed{}, true)
    seed, err := seedClient.AddTorrent(meta)
    if err != nil {
        t.Fatal(err)
    }
    if got := seed.BytesCompleted(); got != fixtureSize {
        t.Fatalf("local fixture seeder initialized %d of %d bytes", got, fixtureSize)
    }

    stor := NewStorage(cacheBudget)
    consumer := loopbackClient(t, stor, false)
    tor, err := consumer.AddTorrent(meta)
    if err != nil {
        t.Fatal(err)
    }
    cache := stor.GetCache(tor.InfoHash())
    if cache == nil {
        t.Fatal("no RAM cache")
    }
    cache.SetTorrent(tor)
    tor.AddPeers([]torrent.Peer{{IP: net.IPv4(127, 0, 0, 1), Port: seedClient.LocalPort()}})

    // Use the real upstream RAM cache and reader. A local HTTP server drives
    // normal GET and Range requests without the full app or any remote source.
    srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
        reader := cache.NewReader(tor.Files()[0])
        if reader == nil {
            http.Error(w, "reader unavailable", http.StatusServiceUnavailable)
            return
        }
        defer cache.CloseReader(reader)
        reader.SetContext(req.Context())
        reader.SetReadahead(4 << 20)
        http.ServeContent(w, req, info.Name, time.Unix(1, 0), reader)
    }))
    defer srv.Close()

    var peak int64
    sample := func() {
        var allocated int64
        for _, piece := range cache.getPieces() {
            if piece.mPiece == nil {
                t.Fatal("unexpected disk-backed piece")
            }
            allocated += piece.mPiece.allocated()
        }
        if allocated > peak {
            peak = allocated
        }
    }

    client := &http.Client{Timeout: 4 * time.Minute, Transport: &http.Transport{}}
    defer client.CloseIdleConnections()

    read := func(start, length int64, partial bool) {
        t.Helper()
        req, err := http.NewRequest(http.MethodGet, srv.URL, nil)
        if err != nil {
            t.Fatal(err)
        }
        if partial {
            req.Header.Set("Range", fmt.Sprintf("bytes=%d-%d", start, start+length-1))
        }
        response, err := client.Do(req)
        if err != nil {
            t.Fatal(err)
        }
        defer response.Body.Close()
        wanted := http.StatusOK
        if partial {
            wanted = http.StatusPartialContent
            expected := fmt.Sprintf("bytes %d-%d/%d", start, start+length-1, fixtureSize)
            if got := response.Header.Get("Content-Range"); got != expected {
                t.Fatalf("Content-Range %q, want %q", got, expected)
            }
        }
        if response.StatusCode != wanted || response.ContentLength != length {
            t.Fatalf("status=%d length=%d, want %d/%d", response.StatusCode, response.ContentLength, wanted, length)
        }
        buf := make([]byte, 256<<10)
        expected := make([]byte, len(buf))
        for consumed := int64(0); consumed < length; {
            size := int64(len(buf))
            if length-consumed < size {
                size = length-consumed
            }
            if _, err := io.ReadFull(response.Body, buf[:size]); err != nil {
                t.Fatalf("offset %d: %v", start+consumed, err)
            }
            fillFixture(expected[:size], start+consumed)
            if !bytes.Equal(buf[:size], expected[:size]) {
                t.Fatalf("data mismatch at offset %d", start+consumed)
            }
            consumed += size
            sample()
        }
        if n, err := response.Body.Read(buf[:1]); n != 0 || err != io.EOF {
            t.Fatalf("unexpected trailing data: %d %v", n, err)
        }
        t.Logf("verified offset=%d length=%d peak_piece_buffers=%d MiB", start, length, peak>>20)
    }

    read(0, fixtureSize, false)
    // An earlier middle position is deliberately outside the initial header region.
    read(24<<20, 2<<20, true)
    read(160<<20, 2<<20, true)
    if peak == 0 || peak > cachePeakLimit {
        t.Fatalf("sampled piece buffer peak %d MiB outside acceptance range (limit %d MiB)", peak>>20, cachePeakLimit>>20)
    }
}
