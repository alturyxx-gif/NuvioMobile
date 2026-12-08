#!/usr/bin/env python3
"""Turns an HEVC MP4 into a Dolby Vision test file by adding a dvcC box to its hvc1 sample entry.

Usage: make-dolby-vision-fixture.py <in.mp4> <out.mp4> <profile> <bl_compatibility_id>

Players pick their decoder from dvcC (DOVIDecoderConfigurationRecord), so this is enough to
exercise decoder selection for a profile, e.g. 7 (UHD Blu-ray) with compatibility id 6. The
picture stays plain HEVC/HDR10. The input must have moov after mdat (ffmpeg's default), so
growing moov moves no sample offsets.
"""
import struct
import sys

CONTAINERS = {b"moov", b"trak", b"mdia", b"minf", b"stbl"}


def boxes(data, start, end):
    pos = start
    while pos < end:
        size, kind = struct.unpack(">I4s", data[pos:pos + 8])
        yield pos, size, kind
        pos += size


def dvcc(profile, compatibility_id):
    level = 6  # 3840x2160@24; decoder selection only looks at the profile
    flags = (profile << 9) | (level << 3) | 0b111  # rpu, el and bl present
    payload = bytes([1, 0]) + struct.pack(">H", flags) + bytes([compatibility_id << 4]) + bytes(19)
    return struct.pack(">I4s", 8 + len(payload), b"dvcC") + payload


def main():
    source, target, profile, compatibility_id = sys.argv[1], sys.argv[2], int(sys.argv[3]), int(sys.argv[4])
    data = bytearray(open(source, "rb").read())
    top = list(boxes(data, 0, len(data)))
    kinds = [kind for _, _, kind in top]
    if kinds.index(b"moov") < kinds.index(b"mdat"):
        sys.exit("moov must come after mdat")
    box = dvcc(profile, compatibility_id)
    path = []  # (offset) of every box to grow

    def find(start, end):
        for pos, size, kind in boxes(data, start, end):
            if kind in CONTAINERS:
                path.append(pos)
                found = find(pos + 8, pos + size)
                if found:
                    return found
                path.pop()
            elif kind == b"stsd":
                path.append(pos)
                # stsd: version/flags + entry count, then sample entries
                for entry, entry_size, entry_kind in boxes(data, pos + 16, pos + size):
                    if entry_kind in (b"hvc1", b"hev1"):
                        path.append(entry)
                        return entry + entry_size
                path.pop()
        return False

    insert_at = find(0, len(data))
    if not insert_at:
        sys.exit("no hvc1/hev1 sample entry found")
    for pos in path:
        size = struct.unpack(">I", data[pos:pos + 4])[0]
        data[pos:pos + 4] = struct.pack(">I", size + len(box))
    data[insert_at:insert_at] = box
    open(target, "wb").write(data)


if __name__ == "__main__":
    main()
