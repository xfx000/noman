"""Reproduce original FSB text consumption without importing its application or writing files."""
import ast
import json
import subprocess
import sys
from typing import Any
from google.protobuf.json_format import ParseDict
from a2a.helpers import get_stream_response_text
from a2a.types import StreamResponse

source = subprocess.run(["git", "-C", sys.argv[1], "show", "HEAD:app/services/external_a2a_service.py"],
                        check=True, capture_output=True, encoding="utf-8").stdout
function = next(node for node in ast.parse(source).body
                if isinstance(node, ast.FunctionDef) and node.name == "_stream_response_text")
namespace = dict(globals())
exec(compile(ast.Module(body=[function], type_ignores=[]), "fsb-head-text-parser", "exec"), namespace)
assert 'text = "\\n".join(x for x in texts if x).strip()' in source, "Recheck FSB history assembly"

def inspect(chunks, final=None):
    values = []
    for index, chunk in enumerate(chunks + ([] if final is None else [final])):
        snapshot = final is not None and index == len(chunks)
        event = ParseDict({"artifactUpdate": {"taskId": "test", "contextId": "test",
            "artifact": {"artifactId": "answer", "parts": [{"text": chunk}]},
            "append": not snapshot and index > 0, "lastChunk": snapshot}}, StreamResponse())
        text = namespace["_stream_response_text"](event)
        if text:
            values.append(text)
    return {"live": "".join(values), "history": "\n".join(values).strip()}

space = inspect(["Hello", " ", "world"])
snapshot = inspect(["你好，", "FSB"], "你好，FSB")
assert space == {"live": "Helloworld", "history": "Hello\nworld"}
assert snapshot == {"live": "你好，FSB你好，FSB", "history": "你好，\nFSB\n你好，FSB"}
print(json.dumps({"space_loss": space, "snapshot_duplication": snapshot}, ensure_ascii=False, indent=2))
