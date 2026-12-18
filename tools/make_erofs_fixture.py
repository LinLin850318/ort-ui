#!/usr/bin/env python3
"""生成测试用的最小 EROFS 镜像。

本机没有 erofs-utils 的 mkfs.erofs，所以这里按 on-disk 格式手写一张：一个根目录（内联
目录数据）、一个 etc/hdfconfig 子目录（两层内联），三个 flat-plain 文件。目的是让
ErofsReader 在真实字节上跑，而不是在 mock 上。

布局：
  块 0：超级块在偏移 1024，块大小 4096，meta_blkaddr=1，root_nid=0
  块 1：元数据
    nid 0  /            dir, inline, 项：. / build.prop / etc
    nid 3  /etc         dir, inline, 项：. / hdfconfig
    nid 6  /etc/hdfconfig dir, inline, 项：. / device_info.hcb / audio.hcb
    nid 10 /etc/hdfconfig/device_info.hcb  reg, plain, 0 字节
    nid 11 /etc/hdfconfig/audio.hcb        reg, plain, 0 字节
    nid 12 /build.prop  reg, plain, 块 2
  块 2：build.prop 内容
"""
import struct

BS = 4096
S_IFDIR = 0x4000
S_IFREG = 0x8000
MAGIC = 0xE0F5E1E2


def dirent_block(entries, bs=BS):
    """entries: [(name, nid, type)] -> (dir 数据, 名字区起点)"""
    names = b""
    offs = []
    base = 12 * len(entries)
    for name, _, _ in entries:
        offs.append(base + len(names))
        names += name.encode()
    out = b""
    for (name, nid, ftype), off in zip(entries, offs):
        out += struct.pack("<QHBB", nid, off, ftype, 0)
    data = out + names
    assert len(data) <= bs
    return data


def inode(mode, size, layout, raw, nlink=1, xattr=0):
    fmt = (layout << 1)  # version 0
    body = struct.pack("<HHHHIIIIHHI", fmt, xattr, mode, nlink, size, 0, raw, 0, 0, 0, 0)
    assert len(body) == 32
    return body


def build(build_prop: bytes) -> bytes:
    img = bytearray(BS * 5)

    root_dir = dirent_block([(".", 0, 2), ("build.prop", 12, 1), ("etc", 3, 2)])
    etc_dir = dirent_block([(".", 3, 2), ("hdfconfig", 6, 2)])
    hdf_dir = dirent_block([(".", 6, 2), ("device_info.hcb", 10, 1), ("audio.hcb", 11, 1)])

    def put(nid, data):
        at = BS + nid * 32
        img[at:at + len(data)] = data

    put(0, inode(S_IFDIR | 0o755, len(root_dir), 2, 0, nlink=3) + root_dir)
    put(3, inode(S_IFDIR | 0o755, len(etc_dir), 2, 0, nlink=3) + etc_dir)
    put(6, inode(S_IFDIR | 0o755, len(hdf_dir), 2, 0, nlink=3) + hdf_dir)
    put(10, inode(S_IFREG | 0o644, 0, 0, 3))
    put(11, inode(S_IFREG | 0o644, 0, 0, 4))
    put(12, inode(S_IFREG | 0o644, len(build_prop), 0, 2))
    img[BS * 2:BS * 2 + len(build_prop)] = build_prop

    sb = bytearray(128)
    struct.pack_into("<I", sb, 0, MAGIC)
    sb[12] = 12          # blkszbits
    struct.pack_into("<H", sb, 14, 0)   # root_nid
    struct.pack_into("<I", sb, 36, 5)   # blocks
    struct.pack_into("<I", sb, 40, 1)   # meta_blkaddr
    sb[64:64 + 6] = b"system"
    struct.pack_into("<I", sb, 80, 0)   # feature_incompat
    img[1024:1024 + 128] = sb
    return bytes(img)


if __name__ == "__main__":
    import sys
    props = (
        b"ro.product.model=ORT Test\n"
        b"ro.build.version.sdk=36\n"
        b"ro.build.version.release=16\n"
    )
    target = sys.argv[1] if len(sys.argv) > 1 else "erofs-sample.img"
    with open(target, "wb") as fh:
        fh.write(build(props))
    print(target, "written")