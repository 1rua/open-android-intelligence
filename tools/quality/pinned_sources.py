import json
import re
from hashlib import sha256
from pathlib import PurePosixPath

REMOTE_MANIFESTS = (
    "integrations/oai-android-mcp/test/fixtures/dsh-remote/source.json",
    "tools/remote/fixtures/dsh-remote/source.json",
    "tools/remote/fixtures/media-upstream/source.json",
    "tools/remote-interop/fixtures/source.json",
    "tools/remote-interop/harness-fixtures/source.json",
    "tools/remote-interop/release-fixtures/source.json",
    "tools/remote-server/fixtures/source.json",
)
# KaTeX 的 JS 摘要与同目录 README 中的离线发行记录一致。
KATEX_SCRIPT = "apps/android/conversation-ui/src/main/assets/katex/katex.min.js"
KATEX_DIGEST = "e8d885505949f3a5f4abdd5dd0d53696bd1371ad26ffbf4f310dcd77c8cdae89"


def manifest_entries(manifest, content):
    data = json.loads(content)
    if not isinstance(data, dict) or not isinstance(data.get("files"), list):
        # 清单必须与固定来源校验使用同一文件列表。
        raise ValueError(f"固定来源清单缺少文件列表：{manifest}")
    base = PurePosixPath(manifest).parent
    for entry in data["files"]:
        yield manifest_entry(base, entry)


def manifest_entry(base, entry):
    if not isinstance(entry, dict):
        # 避免无效的条目对象被解释为可豁免路径。
        raise ValueError(f"固定来源条目无效：{base}")
    path = entry.get("fixture", entry.get("path"))
    digest = entry.get("sha256")
    if not valid_member(path) or not isinstance(digest, str) or not re.fullmatch(r"[a-f0-9]{64}", digest):
        # 不信任越界路径或未登记有效摘要的文件。
        raise ValueError(f"固定来源路径或摘要无效：{base}/{path}")
    return str(base / path), digest


def valid_member(path):
    return (
        isinstance(path, str) and bool(path) and "\\" not in path
        and not PurePosixPath(path).is_absolute() and ".." not in PurePosixPath(path).parts
    )


def pinned_sources(read_sources):
    digests = {KATEX_SCRIPT: KATEX_DIGEST}
    for manifest, content in read_sources(REMOTE_MANIFESTS):
        digests.update(manifest_entries(manifest, content))
    return {path for path, content in read_sources(digests) if sha256(content).hexdigest() == digests[path]}
