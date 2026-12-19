package main

import (
    "strings"
    "testing"
    "github.com/anacrolix/torrent/bencode"
    "github.com/anacrolix/torrent/metainfo"
)

func TestVerifiedMagnetSpec(t *testing.T) {
    info := &metainfo.Info{PieceLength:pieceSize, Name:"original.mp4", Length:1, Pieces:make([]byte,20)}
    raw, err := bencode.Marshal(info)
    if err != nil { t.Fatal(err) }
    known := &metainfo.MetaInfo{InfoBytes:raw, Announce:"https://official.example/announce"}
    link := "magnet:?xt=urn:btih:" + known.HashInfoBytes().HexString() + "&tr=https%3A%2F%2Fsource.example%2Fannounce"
    spec, verified, err := magnetSpec(link,known)
    if err != nil || !verified || string(spec.InfoBytes)!=string(raw) { t.Fatalf("matching metadata not loaded: %v", err) }
    if len(spec.Trackers)!=2 || spec.Trackers[0][0]!="https://source.example/announce" || spec.Trackers[1][0]!=known.Announce {
        t.Fatal("tracker hints lost")
    }
    spec, verified, err = magnetSpec("magnet:?xt=urn:btih:"+strings.Repeat("a",40),known)
    if err != nil || verified || len(spec.InfoBytes)!=0 { t.Fatal("mismatched hash must not load metadata") }
}
