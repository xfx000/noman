"""Read exported Qiqi statusUpdate JSON from stdin and exercise FSB HEAD's pure HITL helpers."""
import json
import subprocess
import sys

source = subprocess.run(["git", "-C", sys.argv[1], "show", "HEAD:app/services/a2a_hitl.py"],
                        check=True, capture_output=True, encoding="utf-8").stdout
# This module contains only pure protocol helpers and stdlib/protobuf imports;
# do not import FSB's app package or settings from the dirty working tree.
namespace = dict(globals())
exec(compile(source, "fsb-head-hitl", "exec"), namespace)
pause = json.load(sys.stdin)
handoff = namespace["parse_handoff"](task_id=pause["taskId"], context_id=pause["contextId"],
    metadata=pause["status"]["message"]["metadata"], resume_token="local-contract-test-token")
public = namespace["hitl_public_view"](handoff)
prompt = public["tools"][0]["display_prompt"]
assert "\n\n" in prompt and "\n- " in prompt, "Plan paragraphs and lists must survive the A2A/FSB handoff"
for value in ["销售分析", "收入", "sales", "销售趋势", "按月比较", "趋势图", "折线图"]:
    assert value in prompt, f"Missing public plan detail: {value}"
assert "resume_token" not in json.dumps(public)
assert "local-contract-test-token" not in json.dumps(public)
for approved in [True, False]:
    encoded = namespace["encode_decisions"](handoff, {"plan-call": approved})
    assert encoded[0]["toolCallId"] == "plan-call" and encoded[0]["approved"] is approved
    assert encoded[0]["responseType"] == "user-confirmation"
print("PASS: original FSB HITL parser and public card preserve plan details and approval/rejection contract; no UI/remote acceptance claimed.")
