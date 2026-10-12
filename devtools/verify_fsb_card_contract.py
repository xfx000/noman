"""Read a Qiqi Nacos publication JSON from stdin; verify against unmodified FSB HEAD.

Run using fsb-console-api's Python environment (a2a-sdk installed). No server,
configuration secrets, database, Registry writes, or imports of FSB app code.
"""
from __future__ import annotations

import argparse
import ast
from copy import deepcopy
from dataclasses import dataclass
import json
import subprocess
import sys
from typing import Any

from a2a.client.card_resolver import parse_agent_card


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--fsb-repo", required=True)
    args = parser.parse_args()
    source = subprocess.run(
        ["git", "-C", args.fsb_repo, "show", "HEAD:app/services/nacos_a2a_card_client.py"],
        check=True, capture_output=True, encoding="utf-8",
    ).stdout
    # Load only the original pure parser and its result type. Do not import
    # settings or instantiate clients; the working tree may contain other work.
    definitions = [node for node in ast.parse(source).body
                   if isinstance(node, (ast.ClassDef, ast.FunctionDef))
                   and node.name in {"NacosAgentCard", "_parse_card"}]
    if len(definitions) != 2:
        raise RuntimeError("FSB HEAD parser shape changed; review this verifier")
    namespace = dict(globals())
    exec(compile(ast.Module(body=definitions, type_ignores=[]), "fsb-head-card-parser", "exec"), namespace)
    raw = json.load(sys.stdin)
    snapshot = deepcopy(raw)
    registry = namespace["_parse_card"](raw)
    assert registry.name and registry.url and registry.url.endswith("/a2a")
    assert registry.streaming_supported
    assert registry.protocol_version == "1.0"
    card = parse_agent_card(deepcopy(registry.raw))
    assert card.name == registry.name
    assert any(interface.url == registry.url and interface.protocol_binding == "JSONRPC"
               and interface.protocol_version == "1.0" for interface in card.supported_interfaces)
    wat = card.security_schemes["wat"]
    assert wat.WhichOneof("scheme") == "http_auth_security_scheme", "WAT discriminator lost"
    assert wat.http_auth_security_scheme.scheme == "bearer"
    assert wat.http_auth_security_scheme.bearer_format == "WAT"
    assert any("wat" in requirement.schemes for requirement in card.security_requirements)
    assert {"text/plain", "text/csv", "application/vnd.ms-excel",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"} <= set(card.default_input_modes)
    assert "data-analysis" in registry.skills
    assert raw == snapshot, "Published source card must not be mutated"
    revision = subprocess.run(["git", "-C", args.fsb_repo, "rev-parse", "HEAD"],
                              check=True, capture_output=True, encoding="utf-8").stdout.strip()
    print(f"PASS: FSB HEAD {revision}; original Registry parser + installed A2A SDK; "
          "endpoint, protocol, WAT, skills, input modes. Offline contract only.")


if __name__ == "__main__":
    main()
