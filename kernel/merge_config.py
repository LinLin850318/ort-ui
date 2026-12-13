#!/usr/bin/env python3
"""把若干 Kconfig 片段合并进一份 .config。

和内核自带 scripts/kconfig/merge_config.sh 的语义一致：
- `CONFIG_X=y` / `CONFIG_X="str"` / `CONFIG_X=int` 覆盖已有值；
- `# CONFIG_X is not set` 表示关掉；
- 片段里的注释与空行忽略；
- 冲突策略 `-m`（默认）后者覆盖前者，`--fail` 出现同一键不同值直接报错。
不做依赖求解：依赖没满足的符号在 `make olddefconfig` 时才被清掉，脚本会提示。
"""
from __future__ import annotations

import argparse
import re
import sys
from pathlib import Path

SET = re.compile(r"^(CONFIG_[A-Za-z0-9_]+)=(.*)$")
UNSET = re.compile(r"^# (CONFIG_[A-Za-z0-9_]+) is not set$")


def read_pairs(path: Path):
    out = []
    for raw in path.read_text(encoding="utf-8", errors="replace").splitlines():
        line = raw.strip()
        m = SET.match(line)
        if m:
            out.append((m.group(1), m.group(2)))
            continue
        m = UNSET.match(line)
        if m:
            out.append((m.group(1), "n"))
    return out


def main(argv=None) -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--base", help="基础 .config；不给则只输出片段合集")
    ap.add_argument("--out", required=True)
    ap.add_argument("--fail", action="store_true", help="同键不同值时报错而不是覆盖")
    ap.add_argument("fragments", nargs="+")
    a = ap.parse_args(argv)

    values: dict[str, str] = {}
    order: list[str] = []
    if a.base:
        for k, v in read_pairs(Path(a.base)):
            if k not in values:
                order.append(k)
            values[k] = v

    conflicts = []
    for f in a.fragments:
        for k, v in read_pairs(Path(f)):
            if k in values and values[k] != v:
                conflicts.append((k, values[k], v, f))
            if k not in values:
                order.append(k)
            values[k] = v

    lines = ["# 由 kernel/merge_config.py 生成，勿手改", ""]
    for k in order:
        v = values[k]
        lines.append(f"# {k} is not set" if v == "n" else f"{k}={v}")
    Path(a.out).write_text("\n".join(lines) + "\n", encoding="utf-8")

    for k, old, new, f in conflicts:
        msg = f"{k}: {old} -> {new} ({Path(f).name})"
        print(("冲突 " if a.fail else "覆盖 ") + msg, file=sys.stderr)
    if conflicts and a.fail:
        return 2
    print(f"已写出 {a.out}，{len(values)} 个符号")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
