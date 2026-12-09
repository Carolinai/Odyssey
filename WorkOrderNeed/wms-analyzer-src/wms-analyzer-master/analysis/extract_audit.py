# -*- coding: utf-8 -*-
"""把 data/audit/*.log 解析成便于分析的 TSV（只读，不改动源文件）。

字段顺序与 AuditService.recordAsk 一致（第 16 个字段老行可能没有）：
0 时间 / 1 类型 / 2 用户 / 3 userId / 4 projectKey / 5 sessionKey / 6 问题 /
7 分支 / 8 模型 / 9 工具次数 / 10 回答字符数 / 11 耗时ms / 12 ok|error / 13 工具轨迹 / 14 备注 / 15 附件id
"""
import re
import sys
from pathlib import Path

FIELDS = ["time", "type", "user", "userId", "projectKey", "sessionKey", "question",
          "branches", "model", "toolCalls", "answerChars", "elapsedMs", "status",
          "toolTrace", "note", "attachmentIds"]

# note 里的耗时拆分：模型 9.6s（1 轮） · 工具 0.0s · 同步 3.2s · ...
RE_MODEL = re.compile(r"模型\s*([\d.]+)s（(\d+)\s*轮）")
RE_TOOL = re.compile(r"工具\s*([\d.]+)s")
RE_SYNC = re.compile(r"同步\s*([\d.]+)s")


def parse_line(line):
    f = line.split("\t")
    row = {name: (f[i] if i < len(f) else "") for i, name in enumerate(FIELDS)}
    note = row["note"]
    m = RE_MODEL.search(note)
    row["modelSec"] = m.group(1) if m else ""
    row["rounds"] = m.group(2) if m else ""
    m = RE_TOOL.search(note)
    row["toolSec"] = m.group(1) if m else ""
    m = RE_SYNC.search(note)
    row["syncSec"] = m.group(1) if m else ""
    return row


def clean(row):
    """落成语料前把制表符/换行压成空格 —— 否则写 TSV 时会把一列劈成两列。"""
    return {k: str(v).replace("\t", " ").replace("\r", " ").replace("\n", " ")
            for k, v in row.items()}


def read_dir(src):
    """按日期顺序读出目录里全部日志行（非 ask 的也算，调用方自己筛）。"""
    rows = []
    for path in sorted(Path(src).glob("*.log")):
        text = path.read_text(encoding="utf-8", errors="replace")
        for line in text.splitlines():
            if line.strip():
                row = parse_line(line)
                row["_file"] = path.name
                rows.append(row)
    return rows


def main(src, out):
    rows = read_dir(src)
    asks = [r for r in rows if r["type"] == "ask"]
    cols = FIELDS + ["modelSec", "rounds", "toolSec", "syncSec"]
    with open(out, "w", encoding="utf-8", newline="") as fh:
        fh.write("\t".join(cols) + "\n")
        for r in asks:
            # 轨迹太长，试跑阶段不要
            r = clean(r)
            fh.write("\t".join(r[c] for c in cols) + "\n")
    other = {}
    for r in rows:
        if r["type"] != "ask":
            other[r["type"]] = other.get(r["type"], 0) + 1
    # 非提问事件与外挂信息另外记一份：汇报材料要用，但它们是"行"级的、不在提问表里
    meta = {
        "raw_lines": len(rows),
        "asks": len(asks),
        "types": other,
        "marks": other.get("ask_mark", 0),
        "alerts": sum(1 for r in asks if "代码安全告警" in r["note"]),
        "attachments": sum(1 for r in asks if r["attachmentIds"]),
        "files": len(list(Path(src).glob("*.log"))),
    }
    with open(Path(out).with_name("audit_meta.json"), "w", encoding="utf-8") as fh:
        import json
        json.dump(meta, fh, ensure_ascii=False, indent=1)
    print("src=%s" % src)
    print("lines=%d asks=%d files=%d" % (len(rows), len(asks), meta["files"]))
    print("non-ask=%s" % (other or "none"))


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2])