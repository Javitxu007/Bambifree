"""Hash exactly the bencoded info dictionary of the existing licensed fixtures."""
from pathlib import Path
import hashlib

def skip(data, i, depth=0):
    if depth > 64 or i >= len(data):
        raise ValueError("invalid bencode")
    c = data[i:i+1]
    if c == b'i':
        return data.index(b'e', i+1) + 1
    if c in (b'd', b'l'):
        i += 1
        while data[i:i+1] != b'e':
            i = skip(data, i, depth+1)
        return i+1
    colon = data.index(b':', i)
    n = int(data[i:colon])
    if n < 0 or colon+1+n > len(data):
        raise ValueError("invalid string")
    return colon+1+n

def info_hash(path):
    data = path.read_bytes()
    if data[:1] != b'd':
        raise ValueError("not a torrent")
    i = 1
    while data[i:i+1] != b'e':
        key_end = skip(data, i)
        key = data[i:key_end]
        value_end = skip(data, key_end)
        if key == b'4:info':
            return hashlib.sha1(data[key_end:value_end]).hexdigest()
        i = value_end
    raise ValueError("missing info")

if __name__ == '__main__':
    fixtures = {'tt2285752': 'tears.torrent', 'tt1727587': 'sintel.torrent'}
    assets = Path('app/src/main/assets')
    rows = ',\n        '.join(f'"{imdb}" to "{info_hash(assets / file)}"' for imdb, file in fixtures.items())
    target = Path('core/data/src/main/kotlin/com/shieldstream/tv/data/repository/streams/VerifiedOpenHashes.kt')
    target.write_text('package com.shieldstream.tv.data.repository.streams\n\ninternal object VerifiedOpenHashes {\n    val byImdb = mapOf(\n        ' + rows + '\n    )\n}\n')
