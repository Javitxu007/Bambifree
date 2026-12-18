#!/usr/bin/env python3
"""Generate bounded-storage, 30 min synthetic fragmented-MP4 metainfo."""
import hashlib, struct, sys
from pathlib import Path
N=900
TIMESCALE=90000
DURATION=180000
PIECE=512*1024

def boxes(b, start, end):
    while start < end:
        size, typ = struct.unpack_from('>I4s',b,start)
        assert 8 <= size <= end-start, (size,typ)
        yield start, size, typ
        start += size
    assert start == end

def descend(b, start, end):
    for pos,n,typ in boxes(b,start,end):
        yield pos,n,typ
        if typ in {b'moov',b'trak',b'mdia',b'mvex',b'moof',b'traf'}:
            yield from descend(b,pos+8,pos+n)

def encode(x):
    if isinstance(x,int): return b'i'+str(x).encode()+b'e'
    if isinstance(x,bytes): return str(len(x)).encode()+b':'+x
    if isinstance(x,dict): return b'd'+b''.join(encode(k)+encode(x[k]) for k in sorted(x))+b'e'
    raise TypeError(type(x))

def main(source, out):
    raw=Path(source).read_bytes(); out=Path(out);out.mkdir(parents=True,exist_ok=True)
    outer=list(boxes(raw,0,len(raw)))
    assert [t for _,_,t in outer]==[b'ftyp',b'moov',b'moof',b'mdat']
    cut=outer[2][0]; init=bytearray(raw[:cut]);frag=bytearray(raw[cut:])
    for p,n,t in descend(init,0,len(init)):
        if t in {b'mvhd',b'mdhd',b'tkhd'}:
            assert init[p+8]==0
            if t==b'tkhd': offset=p+28; dur=N*2000
            else:
                scale=struct.unpack_from('>I',init,p+20)[0]
                offset=p+24; dur=N*2*scale
            struct.pack_into('>I',init,offset,dur)
    seq=tfdt=None
    for p,n,t in descend(frag,0,len(frag)):
        if t==b'mfhd': seq=p+12
        if t==b'tfdt':
            assert frag[p+8]==1
            tfdt=p+12
    assert seq is not None and tfdt is not None
    assert len(frag)<0x80000000
    # SIDX enables accurate seek and duration without generating the entire movie.
    index=struct.pack('>IIIIIHH',0,1,TIMESCALE,0,0,0,N)+struct.pack('>III',len(frag),DURATION,0x90000000)*N
    init.extend(struct.pack('>I4s',len(index)+8,b'sidx')+index)
    (out/'stress-init.mp4').write_bytes(init)
    (out/'stress-fragment.mp4').write_bytes(frag)
    (out/'stress-layout.txt').write_text(f'{seq} {tfdt} {N} {DURATION}\n')
    pieces=bytearray(); pending=bytearray()
    def consume(data):
        nonlocal pending
        pending.extend(data)
        offset=0
        while len(pending)-offset>=PIECE:
            pieces.extend(hashlib.sha1(memoryview(pending)[offset:offset+PIECE]).digest());offset+=PIECE
        if offset: del pending[:offset]
    consume(init)
    for i in range(N):
        struct.pack_into('>I',frag,seq,i+1);struct.pack_into('>Q',frag,tfdt,i*DURATION)
        consume(frag)
    if pending: pieces.extend(hashlib.sha1(pending).digest())
    size=len(init)+N*len(frag)
    assert 2*1024**3 < size < 5*1024**3
    meta={b'info':{b'length':size,b'name':b'stress-1080p.mp4',b'piece length':PIECE,b'pieces':bytes(pieces)}}
    (out/'stress.torrent').write_bytes(encode(meta))
    print(f'{size} bytes, {N*2}s, {size*8/(N*2)/1e6:.2f} Mbit/s, {len(pieces)//20} pieces')

if __name__=='__main__': main(*sys.argv[1:])
