#!/usr/bin/env python3
"""
otapull —— 从 OTA payload.bin 里只取一个分区，不下载整个包。

系统包动辄 11GB，手机存储和电脑磁盘都放不下，但真正需要的只是 system 分区。
payload.bin 由 update_engine 格式定义：20 字节头 + protobuf manifest + 数据区，
每个 InstallOperation 带目标块区（dst extents）和一段数据（可能 xz/bz2 压缩）。
这里解析 manifest，算出目标分区的数据落在文件的哪些字节区间，用 HTTP Range
只拉这些区间，边拉边解，按块区写进一个稀疏的原始分区镜像。

用法:
  otapull.py <payload 直链> <分区名> <输出.img> [--manifest-only]

分区名一般是 system / system_a / product / vendor。--manifest-only 只打印清单。
"""
import sys, struct, zlib, lzma, bz2, urllib.request, os, time

MAGIC = b"CrAU"
# 分享票据约 5 分钟过期，410 时用分享 token 重取一条
SHARE = None
CUR_URL = None


def refresh_ticket():
    """向 FusionUpdater 分享页重取一条 /d/ 直链。"""
    global CUR_URL
    if not SHARE:
        return False
    import urllib.error
    class NoRedirect(urllib.request.HTTPRedirectHandler):
        def redirect_request(self, *a, **k):
            return None
    op = urllib.request.build_opener(NoRedirect)
    meta = f"https://fusionupdater.cn/firmware-share/coloros/{SHARE}?download=true"
    try:
        op.open(meta, timeout=40)
    except urllib.error.HTTPError as e:
        loc = e.headers.get("Location")
        if e.code in (301, 302, 303, 307, 308) and loc:
            CUR_URL = loc
            print("  票据已刷新", flush=True)
            return True
    return False


def fetch(url, start, end, retries=6):
    """闭区间 Range 请求，返回 bytes。"""
    global CUR_URL
    last = None
    for i in range(retries):
        try:
            req = urllib.request.Request(url, headers={
                "Range": f"bytes={start}-{end}",
                "User-Agent": "Mozilla/5.0",
            })
            with urllib.request.urlopen(req, timeout=180) as r:
                data = r.read()
            if len(data) != end - start + 1:
                raise IOError(f"短读 {len(data)} != {end - start + 1}")
            return data
        except Exception as e:      # 429 要退避一分钟以上，短读稍等
            last = e
            code = getattr(e, "code", 0)
            if code in (401, 403, 410):
                if CUR_URL and refresh_ticket():
                    url = CUR_URL
                    last = None
                    continue
            if code in (429, 402, 503):
                print(f"  被限流，等 65s 再试（{i+1}/{retries}）", flush=True)
                time.sleep(65)
            else:
                time.sleep(3 + 4 * i)
    raise last


def varint(buf, i):
    shift = 0
    val = 0
    while True:
        b = buf[i]; i += 1
        val |= (b & 0x7F) << shift
        if not b & 0x80:
            return val, i
        shift += 7


def fields(buf):
    """把 protobuf 消息拆成 [(field_no, wire_type, value_bytes|int)]。"""
    out = []
    i = 0
    n = len(buf)
    while i < n:
        key, i = varint(buf, i)
        fno, wt = key >> 3, key & 7
        if wt == 0:
            v, i = varint(buf, i)
            out.append((fno, wt, v))
        elif wt == 2:
            ln, i = varint(buf, i)
            out.append((fno, wt, buf[i:i + ln]))
            i += ln
        elif wt == 5:
            out.append((fno, wt, buf[i:i + 4])); i += 4
        elif wt == 1:
            out.append((fno, wt, buf[i:i + 8])); i += 8
        else:
            break
    return out


def as_int(b):
    return int.from_bytes(b, "little") if isinstance(b, bytes) else b


class Op:
    __slots__ = ("typ", "data_len", "data_off", "dst", "src_len")


TYPES = {0: "REPLACE", 1: "REPLACE_BZ", 2: "MOVE", 3: "BSDIF", 4: "SOURCE_COPY",
         6: "ZERO", 7: "DISCARD", 8: "REPLACE_XZ", 9: "PUFFDIFF", 10: "BROTLI",
         11: "ZUCCHINI"}


def parse_manifest(mb):
    block_size = 4096
    minor = 0
    parts = []
    for fno, wt, val in fields(mb):
        if fno == 3 and wt == 0:
            block_size = val
        elif fno == 12 and wt == 0:
            minor = val
        elif fno == 13 and wt == 2:
            parts.append(val)
    out = []
    for p in parts:
        name = ""
        fs = ""
        ops = []
        for fno, wt, val in fields(p):
            if fno == 1 and wt == 2:
                name = val.decode("utf-8", "replace")
            elif fno == 4 and wt == 2:
                fs = val.decode("utf-8", "replace")
            elif fno == 8 and wt == 2:
                op = Op()
                op.typ = 0; op.data_len = 0; op.data_off = None; op.dst = []
                for f2, w2, v2 in fields(val):
                    if f2 == 1 and w2 == 0:
                        op.typ = v2
                    elif f2 == 2 and w2 == 0:      # data_offset
                        op.data_off = v2
                    elif f2 == 3 and w2 == 0:      # data_length
                        op.data_len = v2
                    elif f2 in (6, 7) and w2 == 2:  # dst_extents（厂商版本号不同）
                        start_blk = nblk = 0
                        for f3, w3, v3 in fields(v2):
                            if f3 == 1 and w3 == 0: start_blk = v3
                            if f3 == 2 and w3 == 0: nblk = v3
                        if nblk:
                            op.dst.append([start_blk, nblk])
                ops.append(op)
        out.append((name, fs, ops))
    return block_size, minor, out


BASE = 0


def payload_span(url):
    """有的直链给的是 zip（里面装 payload.bin），探一下数据起点。"""
    probe = fetch(url, 0, 1023)
    if probe[:4] == MAGIC:
        return 0
    if probe[:4] == b"PK\x03\x04":
        nlen = int.from_bytes(probe[26:28], "little")
        elen = int.from_bytes(probe[28:30], "little")
        off = 30 + nlen + elen
        if probe[off:off + 4] == MAGIC:
            return off
        # 本地头可能不在首块内，按 zip 结构再拉一次
        hdr = fetch(url, 0, off + 3)
        if hdr[off:off + 4] == MAGIC:
            return off
    raise SystemExit("既不是 payload 也不是装着 payload 的 zip")


def main():
    global BASE
    if len(sys.argv) < 3:
        print(__doc__)
        return 2
    global CUR_URL, SHARE
    url, part = sys.argv[1], sys.argv[2]
    CUR_URL = url
    if len(sys.argv) > 4:
        SHARE = sys.argv[4]      # 分享 token，用于自动换票
    out_path = sys.argv[3] if len(sys.argv) > 3 else None
    only_list = "--manifest-only" in sys.argv

    BASE = payload_span(url)
    print("payload 数据起点", BASE)
    head = fetch(url, BASE, BASE + 4095)
    if head[:4] != MAGIC:
        print("不是 payload：", head[:40])
        return 1
    version, msize = struct.unpack(">QQ", head[4:20])
    print(f"payload version={version} manifest={msize} 字节")
    if msize > 8 << 20:
        print("manifest 过大，不像正常 OTA")
        return 1
    if msize + 20 > len(head):
        head = fetch(url, BASE, BASE + msize + 19)
    mb = head[20:20 + msize]
    # 个别厂商在 manifest 前加了几个字节前缀，逐个偏移试到能解出分区为止
    block_size, minor, parts = 4096, 0, []
    for off in range(0, 9):
        try:
            bs, mi, ps = parse_manifest(mb[off:])
        except Exception:
            continue
        if ps:
            block_size, minor, parts = bs, mi, ps
            print("manifest 前缀", off, "字节")
            break
    data_start = BASE + 20 + msize
    # manifest 与数据区之间通常还有 4 字节长度 + 一段签名，靠第一个 xz 魔数对齐
    probe = fetch(url, data_start, data_start + 8191)
    k = probe.find(b"\xfd7zXZ\x00")
    if 0 < k < 4096:
        print("数据区前有", k, "字节签名，已跳过")
        data_start += k
    print(f"block={block_size} minor={minor} 分区 {len(parts)} 个")

    for name, fs, ops in parts:
        total = sum(o.data_len for o in ops)
        print(f"  {name:16s} fs={fs or '?':6s} ops={len(ops):5d} 数据 {total/1048576:.1f} MB")
    if only_list:
        return 0

    target = None
    for name, fs, ops in parts:
        if name == part or name == part + "_a" or name.rstrip("_a") == part.rstrip("_a"):
            target = (name, fs, ops)
            break
    if not target:
        print("没有这个分区")
        return 1
    name, fs, ops = target

    # 计算每个 op 的数据偏移：minor>0 时字段自带，否则按顺序累加
    # manifest 里的 data_offset 是"相对数据区起点"，换成文件绝对偏移
    pos = 0
    for o in ops:
        if o.data_off is None:
            o.data_off = pos
        pos = o.data_off + o.data_len
        o.data_off += data_start
    span_lo = min(o.data_off for o in ops if o.data_len) if any(o.data_len for o in ops) else data_start
    span_hi = max(o.data_off + o.data_len for o in ops)
    total_bytes = sum(o.data_len for o in ops)
    print(f"分区 {name}：数据 {total_bytes/1048576:.1f} MB，连续区间 {span_lo}..{span_hi}")

    out_size = 0
    for o in ops:
        for start_blk, nblk in o.dst:
            out_size = max(out_size, (start_blk + nblk) * block_size)
    print(f"目标镜像 {out_size/1048576:.1f} MB，文件系统 {fs or '?'}")

    if only_list or not out_path:
        return 0

    free = os.statvfs(os.path.dirname(os.path.abspath(out_path))).f_bavail * 4096
    if out_size > free:
        print(f"磁盘不够：需要 {out_size/1073741824:.1f} GB，剩余 {free/1073741824:.1f} GB")
        return 1

    # 先把整段数据一次拉下来（分块 + 间隔，避开对方的频率限制），再本地解码
    span_lo = min(o.data_off for o in ops if o.data_len)
    span_hi = max(o.data_off + o.data_len for o in ops)
    span_len = span_hi - span_lo
    tmp = out_path + ".data"
    done0 = os.path.getsize(tmp) if os.path.exists(tmp) else 0
    if done0 > span_len:
        done0 = 0
    if done0 < span_len:
        if done0:
            print(f"  断点续拉：已有 {done0/1048576:.0f} MB", flush=True)
        cf = open(tmp, "ab" if done0 else "wb")
        CH = 32 << 20
        done = done0
        t0 = time.time()
        while done < span_len:
            n = min(CH, span_len - done)
            part = fetch(url, span_lo + done, span_lo + done + n - 1)
            cf.write(part)
            done += n
            el = max(time.time() - t0, 0.1)
            print(f"  拉取 {done/1048576:.0f}/{span_len/1048576:.0f} MB，{done/1048576/el:.1f} MB/s", flush=True)
            time.sleep(2.5)
        cf.close()
    src = open(tmp, "rb")

    f = open(out_path, "wb")
    f.truncate(out_size)          # 稀疏文件，ZERO 的块天然是 0
    written = 0
    CHUNK = 8 << 20
    t0 = time.time()
    for idx, o in enumerate(ops):
        if not o.data_len:
            continue
        src.seek(o.data_off - span_lo)
        buf = src.read(o.data_len)
        if len(buf) != o.data_len:
            print(f"  op{idx} 数据不足，跳过")
            continue
        if o.typ == 8 or o.typ == 1:
            try:
                buf = lzma.decompress(buf) if o.typ == 8 else bz2.decompress(buf)
            except Exception as e:
                print(f"  op{idx} 解压失败 {TYPES.get(o.typ)}: {e}")
                continue
        elif o.typ == 0:
            pass
        elif o.typ == 6:
            continue
        else:
            print(f"  op{idx} 类型 {TYPES.get(o.typ, o.typ)} 跳过")
            continue

        off = 0
        for start_blk, nblk in o.dst:
            n = nblk * block_size
            if off + n > len(buf):
                n = len(buf) - off
            if n <= 0:
                break
            f.seek(start_blk * block_size)
            f.write(buf[off:off + n])
            off += n
            written += n
        if idx % 50 == 0:
            el = time.time() - t0
            print(f"  {idx}/{len(ops)} 写入 {written/1048576:.0f} MB，{written/1048576/max(el,1):.1f} MB/s", flush=True)
    f.close()
    src.close()
    try:
        os.unlink(tmp)
    except OSError:
        pass
    print(f"完成：{out_path} 写 {written/1048576:.1f} MB，用时 {time.time()-t0:.0f}s")
    return 0


if __name__ == "__main__":
    sys.exit(main())