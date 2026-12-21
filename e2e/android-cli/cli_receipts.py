"""按当前请求与会话核对消息回执、助理完成事件和实际界面渲染。"""

import hashlib
import os
import time


def receipt_for(evidence, digest, prior_receipts):
    return next((event for event in evidence
                 if event.get("type") == "message.accepted"
                 and event.get("textSha256") == digest
                 and event.get("clientMessageId")
                 and event.get("messageId") and event.get("conversationId")
                 and event["clientMessageId"] not in prior_receipts), None)


def correlated(event, accepted):
    return event.get("conversationId") == accepted["conversationId"] and (
        event.get("correlationId")
        and event["correlationId"] in (accepted["messageId"], accepted["clientMessageId"], accepted.get("replyCorrelationId"))
        and event.get("at", 0) >= accepted.get("at", 0)
    )


def completed_reply(evidence, accepted):
    return next((event for event in evidence
                 if event.get("type") == "conversation.message.completed"
                 and event.get("sender") == "assistant"
                 and event.get("messageId") and event["messageId"] != accepted["messageId"]
                 and correlated(event, accepted)), None)


def delivered_metrics(evidence, accepted, completed, start):
    metrics = {
        "messageDelivered": True,
        "clientMessageId": accepted["clientMessageId"],
        "messageId": accepted["messageId"],
        "replyMessageId": completed["messageId"],
        "outboundAckLatencyMs": accepted["at"] - int(start * 1000),
        "completedLatencyMs": completed["at"] - accepted["at"],
    }
    first_delta = next((event for event in evidence
                        if event.get("type") == "conversation.message.delta" and correlated(event, accepted)), None)
    if first_delta:
        metrics["sseTimeToFirstTokenMs"] = first_delta["at"] - accepted["at"]
    return metrics


def wait_for_rendered_reply(driver, read_evidence, message, prior_receipts, start):
    digest = hashlib.sha256(message.encode("utf-8")).hexdigest()
    deadline = time.monotonic() + float(os.environ.get("OAI_E2E_REPLY_TIMEOUT_SECONDS", "120"))
    while time.monotonic() < deadline:
        evidence = read_evidence()
        accepted = receipt_for(evidence, digest, prior_receipts)
        completed = completed_reply(evidence, accepted) if accepted else None
        if completed:
            layout = driver.get_layout(no_idle=True)
            marker = f"OaiMessage:{completed['messageId']}:completed"
            if any(marker == str(node.get("contentDescription", node.get("content-desc", ""))) for node in layout):
                return delivered_metrics(evidence, accepted, completed, start)
        time.sleep(0.5)
    return {"messageDelivered": False, "error": "ACK_AGENT_COMPLETION_OR_RENDER_MISSING"}


def send_and_verify(driver, read_evidence, message, start):
    layout = driver.get_layout(no_idle=True)
    composer = driver.find_nodes_by_text(layout, "输入消息") or driver.find_nodes_by_text(layout, "命令")
    center = driver.get_node_center(composer[0]) if composer else None
    if not center or not driver.tap(*center) or not driver.input_text(message):
        return {"messageDelivered": False, "error": "COMPOSER_ACTION_FAILED"}
    # 输入后要重新定位按钮。以发送前已知的回执排除旧消息，允许设备和宿主时钟偏差。
    send = driver.find_nodes_by_text(driver.get_layout(no_idle=True), "发送")
    send_center = driver.get_node_center(send[0]) if send else None
    if not send_center:
        return {"messageDelivered": False, "error": "SEND_ACTION_MISSING"}
    previous = {e.get("clientMessageId") for e in read_evidence() if e.get("type") == "message.accepted"}
    if not driver.tap(*send_center):
        return {"messageDelivered": False, "error": "SEND_ACTION_MISSING"}
    return wait_for_rendered_reply(driver, read_evidence, message, previous, start)
