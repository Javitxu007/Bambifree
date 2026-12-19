package main

import (
    "fmt"
    "os"
    "path/filepath"
    "testing"
    "time"
)

func TestBoundedDhtBootstrapCache(t *testing.T) {
    root:=t.TempDir()
    work:=filepath.Join(root,"session")
    if err:=os.Mkdir(work,0700); err!=nil { t.Fatal(err) }
    if dhtHintPath(work)!="" { t.Fatal("cache should not be active without public fixture opt-in") }
    if err:=os.WriteFile(filepath.Join(work,"open-dht"),nil,0600); err!=nil { t.Fatal(err) }
    path:=dhtHintPath(work)
    // Synthetic addresses only: this test never opens a network connection.
    bad:=[]string{"127.0.0.1:1234","192.168.1.1:99","100.64.1.2:90","[::1]:90","host.test:123","192.0.2.1:0"}
    for _, addr:=range bad { if publicDhtAddr(addr)!=nil { t.Fatalf("accepted unsafe address %s",addr) } }
    inputs:=append([]string{},bad...)
    for i:=1;i<=100;i++ { inputs=append(inputs,fmt.Sprintf("192.0.2.%d:6881",i)) }
    if n:=saveDhtHints(path,inputs); n!=dhtHintLimit { t.Fatalf("saved %d",n) }
    if n:=len(readDhtHints(path,time.Now())); n!=dhtHintLimit { t.Fatalf("read %d",n) }
    next:=filepath.Join(root,"next-session")
    if err:=os.Mkdir(next,0700); err!=nil { t.Fatal(err) }
    if err:=os.WriteFile(filepath.Join(next,"open-dht"),nil,0600); err!=nil { t.Fatal(err) }
    if dhtHintPath(next)!=path { t.Fatal("second session did not reuse the cache") }
    if n:=len(readDhtHints(path,time.Now().Add(dhtHintTTL+time.Minute))); n!=0 { t.Fatal("stale nodes reused") }
    if n:=saveDhtHints(path,bad); n!=0 { t.Fatal("bad nodes stored") }
    if n:=len(readDhtHints(path,time.Now())); n!=dhtHintLimit { t.Fatal("empty refresh overwrote cache") }
    if err:=os.WriteFile(path,make([]byte,4097),0600); err!=nil { t.Fatal(err) }
    if len(readDhtHints(path,time.Now()))!=0 { t.Fatal("oversized cache accepted") }
}
