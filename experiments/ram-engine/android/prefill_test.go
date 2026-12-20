package main

import (
    "bytes"
    "context"
    "io"
    "testing"
    "time"
)

type testPrefillReader struct {
    ctx context.Context
    data *bytes.Reader
    wait bool
}

func (r *testPrefillReader) SetContext(ctx context.Context) { r.ctx = ctx }
func (r *testPrefillReader) Read(p []byte) (int, error) {
    if r.data.Len() == 0 && r.wait {
        <-r.ctx.Done()
        return 0, r.ctx.Err()
    }
    return r.data.Read(p)
}

func TestBoundedPrefill(t *testing.T) {
    for _, tc := range []struct {
        name string
        length, available, want int64
        wait, fail bool
    }{
        {"fast", 10<<20, 10<<20, 6<<20, false, false},
        {"small", 1<<20, 1<<20, 1<<20, false, false},
        {"slow", 10<<20, 2<<20, 2<<20, true, false},
        {"partial", 10<<20, 3<<20, 3<<20, true, false},
        {"no minimum", 10<<20, 1<<20, 1<<20, true, true},
        {"unexpected EOF", 10<<20, 3<<20, 3<<20, false, true},
    } {
        t.Run(tc.name, func(t *testing.T) {
            r := &testPrefillReader{data:bytes.NewReader(make([]byte, tc.available)), wait:tc.wait}
            ctx, cancel := context.WithTimeout(context.Background(), 500*time.Millisecond)
            defer cancel()
            n, err := boundedPrefill(ctx, r, tc.length, 10*time.Millisecond)
            if n != tc.want || (err != nil) != tc.fail {
                t.Fatalf("got %d, %v; want %d, fail=%v",n,err,tc.want,tc.fail)
            }
        })
    }
}

var _ io.Reader = (*testPrefillReader)(nil)
