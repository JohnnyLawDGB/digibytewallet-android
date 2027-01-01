#!/usr/bin/env python3
"""Packs VP8 pictures into an MP4, which ffmpeg does not: vp8-mp4.py <out.mp4> <width> <height> <in.ivf>...
The width and height are what the file says, whatever the pictures are. Ten pictures a second."""
import struct, sys

u16 = lambda v: struct.pack('>H', v)
u32 = lambda v: struct.pack('>I', v)
def box(kind, *parts):
    body = b''.join(parts)
    return u32(len(body) + 8) + kind + body
def full(kind, *parts): return box(kind, u32(0), *parts)

def pictures(path):
    data, at = open(path, 'rb').read(), 32
    while at < len(data):
        size = struct.unpack('<I', data[at:at + 4])[0]
        yield data[at + 12:at + 12 + size]
        at += 12 + size

out, width, height, inputs = sys.argv[1], int(sys.argv[2]), int(sys.argv[3]), sys.argv[4:]
samples = [p for path in inputs for p in pictures(path)]
count, length = len(samples), len(samples) * 100
matrix = u32(0x10000) + bytes(12) + u32(0x10000) + bytes(12) + u32(0x40000000)
setup = box(b'vpcC', b'\1\0\0\0', bytes([0, 31, 0x82, 1, 1, 1]), u16(0))
entry = box(b'vp08', bytes(6), u16(1), bytes(16), u16(width), u16(height), u32(0x480000) * 2, u32(0), u16(1), bytes(32), u16(24), b'\xff\xff', setup)
def moov(offset): return box(b'moov',
    full(b'mvhd', bytes(8), u32(1000), u32(length), u32(0x10000), u16(0x100), bytes(10), matrix, bytes(24), u32(2)),
    box(b'trak', box(b'tkhd', u32(7), bytes(8), u32(1), bytes(4), u32(length), bytes(16), matrix, u32(width << 16), u32(height << 16)),
        box(b'mdia', full(b'mdhd', bytes(8), u32(1000), u32(length), u32(0x55c40000)), full(b'hdlr', u32(0), b'vide', bytes(13)),
            box(b'minf', full(b'vmhd', bytes(8)), box(b'dinf', full(b'dref', u32(1), box(b'url ', u32(1)))),
                box(b'stbl', full(b'stsd', u32(1), entry), full(b'stts', u32(1), u32(count), u32(100)), full(b'stss', u32(1), u32(1)),
                    full(b'stsc', u32(1), u32(1), u32(count), u32(1)), full(b'stsz', u32(0), u32(count), *[u32(len(s)) for s in samples]),
                    full(b'stco', u32(1), u32(offset)))))))
head = box(b'ftyp', b'isom', u32(0), b'isom')
open(out, 'wb').write(head + moov(len(head) + len(moov(0)) + 8) + box(b'mdat', *samples))
