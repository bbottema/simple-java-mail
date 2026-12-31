"""Run each demo, try its important failure cases, and check the stored results. Fixture mail never leaves Docker."""
import json
import os
import sys
import time
import urllib.error
import urllib.request
import uuid
from concurrent.futures import ThreadPoolExecutor

APP = "http://app:8080"
OPERATOR = {"X-Demo-Operator": "local-operator"}


def request(url, data=None, headers=None, expected=200):
    encoded = json.dumps(data).encode() if data is not None else None
    supplied = {"Content-Type": "application/json", **(headers or {})}
    try:
        response = urllib.request.urlopen(urllib.request.Request(url, data=encoded, headers=supplied), timeout=30)
    except urllib.error.HTTPError as failed:
        response = failed
    with response:
        body = response.read()
        assert response.status == expected, (url, response.status, body[:300])
        return json.loads(body) if body else None


def await_value(read, predicate, description, timeout=60):
    deadline = time.monotonic() + timeout
    last = None
    while time.monotonic() < deadline:
        try:
            last = read()
            if predicate(last):
                return last
        except (OSError, ValueError):
            pass
        time.sleep(0.1)
    raise AssertionError((description, last))


def tenant(name):
    return {"X-Demo-Tenant-Token": f"tenant-{name}-local"}


def tenant_report(name, envelope, recipient="reader@example.test"):
    report = ("From: fixture-postmaster@example.test\r\nTo: bounce@example.test\r\nMIME-Version: 1.0\r\n"
              "Subject: Explicitly injected synthetic notification\r\n"
              "Content-Type: multipart/report; report-type=delivery-status; boundary=dsn\r\n\r\n"
              "--dsn\r\nContent-Type: text/plain\r\n\r\nNot Internet delivery evidence.\r\n"
              "--dsn\r\nContent-Type: message/delivery-status\r\n\r\nReporting-MTA: dns; smtp.example.test\r\n"
              f"Original-Envelope-Id: {envelope}\r\n\r\nFinal-Recipient: rfc822; {recipient}\r\n"
              "Action: failed\r\nStatus: 5.1.1\r\n\r\n--dsn--\r\n").encode()
    supplied = {"Content-Type": "message/rfc822", **tenant(name)}
    with urllib.request.urlopen(urllib.request.Request(f"{APP}/reports", data=report, headers=supplied), timeout=10) as response:
        return json.load(response)


def relaydesk():
    if sys.argv[1:] == ["prepare-restart"]:
        return prepare_route_restart()
    if sys.argv[1:] == ["restart"]:
        return verify_route_restart()
    prefix = uuid.uuid4().hex[:10]
    prove_tenant_isolation(prefix)
    selected = prove_route_replacement(prefix)
    prove_feedback_stays_with_its_tenant(selected)
    prove_refused_warehouse_keeps_route_paused()
    route = prove_failed_replacement_pauses_only_its_tenant(prefix)
    print(json.dumps({"pattern": "relaydesk", "tenantIsolation": True, "independentTenantProgress": True,
                      "waitingReplyStayedInDatabase": True,
                      "credentialRevision": next(item["revision"] for item in route if item["tenant"] == "a"),
                      "oldRouteRetired": True, "inFlightReplyDrained": True, "partialAndUnknownHeld": True,
                      "crossTenantFeedbackRejected": True, "refusedRecipientBlockedActivation": True,
                      "failedReplacementPausedOnlyItsTenant": True}), flush=True)


def prove_tenant_isolation(prefix):
    request(f"{APP}/jobs?tenant=b&id={prefix}_forbidden", {}, tenant("a"), 403)
    request(f"{APP}/wake?tenant=b", {}, tenant("a"), 403)
    assert request(f"{APP}/wake", {}, tenant("a"))["tenant"] == "a"
    before = request("http://smtp-a:8025/stats")["dataStarted"]
    request("http://smtp-a:8025/control", {"blocked": True})
    try:
        request(f"{APP}/jobs?id={prefix}_a", {}, tenant("a"))
        await_value(lambda: request("http://smtp-a:8025/stats"), lambda state: state["dataStarted"] > before,
                    "this tenant A send reaches the fixture barrier")
        # A still has a spare executor queue slot. Its only SMTP connection is busy.
        request(f"{APP}/jobs?id={prefix}_waiting", {}, tenant("a"))
        request(f"{APP}/jobs?id={prefix}_b", {}, tenant("b"))
        await_value(lambda: request(f"{APP}/jobs", headers=tenant("b")),
                    lambda rows: any(row["id"] == f"{prefix}_b" and row["state"] == "SUBMITTED" for row in rows),
                    "tenant B progresses while tenant A is still blocked")
        waiting = next(row for row in request(f"{APP}/jobs", headers=tenant("a")) if row["id"] == f"{prefix}_waiting")
        assert waiting["state"] == "READY" and waiting["message_id"] is None, waiting
    finally:
        request("http://smtp-a:8025/control", {"blocked": False})
    await_value(lambda: request(f"{APP}/jobs", headers=tenant("a")),
                lambda rows: sum(row["id"].startswith(prefix) and row["state"] == "SUBMITTED" for row in rows) == 2,
                "returning the connection wakes A's next reply without a second enqueue")


def route_a():
    return next(item for item in request(f"{APP}/routes", headers=OPERATOR) if item["tenant"] == "a")


def replace_while_sending(prefix, previous):
    # The replacement request waits for the old send. Keep the scenario thread free to release DATA.
    before = request("http://smtp-a:8025/stats")["dataStarted"]
    with ThreadPoolExecutor(max_workers=1) as operator:
        request("http://smtp-a:8025/control", {"blocked": True})
        try:
            request(f"{APP}/jobs?id={prefix}_active", {}, tenant("a"))
            await_value(lambda: request("http://smtp-a:8025/stats"), lambda state: state["dataStarted"] > before,
                        "A's old connection is waiting for permission to send content")
            request("http://smtp-a:8025/control", {"password": "rotated-local-only"})
            rotation = operator.submit(request, f"{APP}/routes?tenant=a", {"password": "rotated-local-only"}, OPERATOR)
            paused = await_value(route_a, lambda state: state["paused"], "the old listener stops accepting work", timeout=8)
            assert paused["retired"] == previous["retired"] and not rotation.done(), paused
            waiting = request(f"{APP}/jobs?id={prefix}_during", {}, tenant("a"))
            assert waiting["state"] == "READY" and waiting["message_id"] is None, waiting
        finally:
            request("http://smtp-a:8025/control", {"blocked": False})
        routes = rotation.result(timeout=30)
    replacement = next(item for item in routes if item["tenant"] == "a")
    assert replacement["retired"] == previous["retired"] + 1, replacement
    assert replacement["revision"] > previous["revision"] and not replacement["paused"], replacement
    return replacement


def prove_route_replacement(prefix):
    request(f"{APP}/jobs?id={prefix}_a", {}, tenant("a"))
    previous = route_a()
    replacement = replace_while_sending(prefix, previous)
    scenarios = ("happy", "partial", "unknown")
    for scenario in scenarios:
        request(f"{APP}/jobs?id={prefix}_{scenario}&scenario={scenario}", {}, tenant("a"))
    expected = {f"{prefix}_{name}" for name in ("a", "waiting", "active", "during", *scenarios)}
    rows = await_value(lambda: request(f"{APP}/jobs", headers=tenant("a")),
                       lambda rows: expected.issubset(row["id"] for row in rows if row["state"] in ("SUBMITTED", "HELD")),
                       "replacement and adverse sends complete")
    selected = {row["id"].removeprefix(prefix + "_"): row for row in rows if row["id"].startswith(prefix)}
    assert selected["active"]["state"] == "SUBMITTED" and selected["active"]["revision"] == previous["revision"], selected
    assert selected["during"]["state"] == "SUBMITTED" and selected["during"]["revision"] == replacement["revision"], selected
    assert selected["happy"]["revision"] == replacement["revision"]
    assert selected["happy"]["state"] == "SUBMITTED" and selected["happy"]["submission"] == "ACCEPTED", selected["happy"]
    assert all(selected[scenario]["observation_id"] for scenario in scenarios), selected
    assert selected["partial"]["state"] == "HELD" and selected["unknown"]["state"] == "HELD"
    assert selected["partial"]["submission"] == "PARTIALLY_ACCEPTED", selected["partial"]
    assert selected["unknown"]["submission"] == "UNKNOWN", selected["unknown"]
    a = request("http://smtp-a:8025/stats")["messages"]
    b = request("http://smtp-b:8025/stats")["messages"]
    for key in ("a", "waiting", "active", "during"):
        assert sum(item["messageId"] == selected[key]["message_id"] for item in a) == 1, selected[key]
    assert all("@a.example.test" in item["sender"] for item in a)
    assert all("@b.example.test" in item["sender"] for item in b)
    return selected


def prove_feedback_stays_with_its_tenant(selected):
    envelope = selected["a"]["message_id"].removeprefix("<").split("@", 1)[0]
    assert tenant_report("a", envelope)["result"] == "CORRELATED"
    assert tenant_report("b", envelope)["result"] == "UNCORRELATED"
    partial = selected["partial"]["message_id"].removeprefix("<").split("@", 1)[0]
    assert tenant_report("a", partial, "reject@example.test")["result"] == "UNCORRELATED"
    assert tenant_report("a", partial)["result"] == "CORRELATED"


def prove_refused_warehouse_keeps_route_paused():
    # A correct password alone cannot qualify this replacement. The customer also requires its warehouse copy.
    before = request("http://smtp-a:8025/stats")
    request("http://smtp-a:8025/control", {"refuseWarehouse": True})
    try:
        refused = request(f"{APP}/routes?tenant=a", {"password": "rotated-local-only"}, OPERATOR, 500)
        assert "Recipient #2" in refused["error"] and "550 5.7.1" in refused["error"]
        assert "@" not in refused["error"] and "rotated-local-only" not in refused["error"]
        print(refused["error"], flush=True)
        assert route_a()["paused"]
        after = request("http://smtp-a:8025/stats")
        assert after["authFailures"] == before["authFailures"]
        assert after["warehouseRefusals"] == before["warehouseRefusals"] + 1
        assert after["dataStarted"] == before["dataStarted"]
    finally:
        request("http://smtp-a:8025/control", {"refuseWarehouse": False})


def prove_failed_replacement_pauses_only_its_tenant(prefix):
    refused = request(f"{APP}/routes?tenant=a", {"password": "wrong-local"}, OPERATOR, 500)
    assert "login" in refused["error"] and "wrong-local" not in refused["error"] and "@" not in refused["error"]
    print(refused["error"], flush=True)
    route = request(f"{APP}/routes", headers=OPERATOR)
    assert any(item["tenant"] == "a" and item["paused"] for item in route)
    request(f"{APP}/jobs?id={prefix}_paused", {}, tenant("a"))
    request(f"{APP}/jobs?id={prefix}_independent", {}, tenant("b"))
    await_value(lambda: request(f"{APP}/jobs", headers=tenant("b")),
                lambda rows: any(row["id"] == prefix + "_independent" and row["state"] == "SUBMITTED" for row in rows),
                "another tenant progresses while replacement is paused")
    assert any(row["id"] == prefix + "_paused" and row["state"] == "READY" for row in request(f"{APP}/jobs", headers=tenant("a")))
    route = request(f"{APP}/routes?tenant=a", {"password": "rotated-local-only"}, OPERATOR)
    revision = next(item["revision"] for item in route if item["tenant"] == "a")
    await_value(lambda: request(f"{APP}/jobs", headers=tenant("a")),
                lambda rows: any(row["id"] == prefix + "_paused" and row["state"] == "SUBMITTED"
                                 and row["revision"] == revision for row in rows),
                "the replacement registration picks up waiting mail under the approved revision")
    return route


def prepare_route_restart():
    assert route_a()["revision"] > 1, "Run the normal RelayDesk scenario first"
    request(f"{APP}/routes?tenant=b", {"password": "wrong-local"}, OPERATOR, 500)
    waiting = request(f"{APP}/jobs?id=restart_waiting_b", {}, tenant("b"))
    assert waiting["state"] == "READY" and waiting["message_id"] is None, waiting
    print("B's replacement failed. Restart the app before running the restart scenario.", flush=True)


def verify_route_restart():
    routes = {route["tenant"]: route for route in request(f"{APP}/routes", headers=OPERATOR)}
    assert routes["b"]["revision"] == 1 and routes["a"]["revision"] > 1, routes
    assert all(route["paused"] and route["retired"] == 0 for route in routes.values()), routes
    for name, password in (("a", "rotated-local-only"), ("b", "local-demo-only")):
        jobs = request(f"{APP}/jobs", headers=tenant(name))
        previous = max(row["revision"] for row in jobs if row["revision"] is not None)
        assert previous == routes[name]["revision"], jobs
        job_id = "restart_waiting_" + name
        waiting = (request(f"{APP}/jobs?id={job_id}", {}, tenant(name)) if name == "a"
                   else next(row for row in jobs if row["id"] == job_id))
        assert waiting["state"] == "READY" and waiting["message_id"] is None, waiting
        request(f"{APP}/routes?tenant={name}", {"password": password}, OPERATOR)
        rows = await_value(lambda: request(f"{APP}/jobs", headers=tenant(name)),
                           lambda jobs: any(job["id"] == job_id and job["state"] == "SUBMITTED"
                                            and job["revision"] == previous + 1 for job in jobs),
                           "only a new approved revision may claim the waiting job")
        attempt = next(row["message_id"] for row in rows if row["id"] == job_id)
        captures = request(f"http://smtp-{name}:8025/stats")["messages"]
        assert sum(item["messageId"] == attempt for item in captures) == 1, captures
    print(json.dumps({"pattern": "relaydesk", "restartRequiresApproval": True, "revisionPreserved": True}), flush=True)


def polar():
    prefix = uuid.uuid4().hex[:10]
    await_value(lambda: request("http://app-second:8080/health"), lambda state: state["status"] == "UP", "second dispatcher readiness")
    routine_charges = prove_statement_gets_its_turn(prefix)
    bulk_proof = prove_shared_limits_do_not_starve_urgent_work(prefix)
    proof = prove_primary_recovery_and_protected_archive(prefix)
    prove_deferred_job_uses_submitted_copy(prefix)
    prove_failed_result_storage_is_visible(prefix + "_observer")
    print(json.dumps({"pattern": "polar-meridian", "urgentNotStarved": True, "sharedBulkCharges": 2,
                      "routineRecipientCharges": routine_charges,
                      "failoverAndRecovery": True, "protectedArchive": proof, "bulkProtectedArchive": bulk_proof,
                      "deferredCopyExcluded": True, "observerFailureVisible": True}), flush=True)


def prove_statement_gets_its_turn(prefix):
    # A two-recipient statement competes with one-recipient invoices. Small limits make both
    # windows visible. Change the budget explicitly instead of racing a one-second timer.
    def allocate(per_second, per_day):
        request(f"{APP}/limits", {"workload": "ROUTINE", "perSecond": per_second, "perDay": per_day}, OPERATOR)

    def enqueue(name, scenario="happy"):
        request(f"{APP}/jobs?id={prefix}_{name}&workload=ROUTINE&scenario={scenario}", {})

    def wait_for(name, expected):
        await_value(lambda: request(f"{APP}/jobs"),
                    lambda rows: any(row["id"] == f"{prefix}_{name}" and expected(row) for row in rows),
                    f"routine job {name} reaches the expected state")

    def submitted(row):
        return row["state"] == "SUBMITTED"

    def charges():
        return [(row["request_id"], row["recipients"]) for row in request(f"{APP}/limits")
                if row["workload"] == "ROUTINE" and row["request_id"].startswith(prefix + "_")]

    allocate(2, 2)
    enqueue("seed")
    wait_for("seed", submitted)
    enqueue("statement", "statement")
    wait_for("statement", lambda row: row["waiting_recipients"] == 2)
    enqueue("invoice")
    wait_for("invoice", submitted)
    expected = [(f"{prefix}_seed", 1), (f"{prefix}_invoice", 1)]
    assert charges() == expected, "The invoice can use the only place left today"

    # Both jobs must be waiting before we open two places. Either dispatcher can claim them.
    allocate(0, 4)
    enqueue("later")
    wait_for("later", lambda row: row["waiting_recipients"] == 1)
    allocate(2, 4)
    wait_for("statement", submitted)
    expected.append((f"{prefix}_statement", 2))
    assert charges() == expected, "The older statement should use the next two places together"

    allocate(2, 5)
    wait_for("later", submitted)
    expected.append((f"{prefix}_later", 1))
    recorded = charges()
    assert recorded == expected, "The last invoice should be charged once"
    return [recipients for _, recipients in recorded]


def prove_shared_limits_do_not_starve_urgent_work(prefix):
    request(f"{APP}/limits", {"workload": "BULK", "perSecond": 0, "perDay": 2}, OPERATOR)
    for index in range(6):
        request(f"{APP}/jobs?id={prefix}_bulk_{index}&workload=BULK&scenario=protected", {})
    request(f"{APP}/jobs?id={prefix}_urgent", {})
    await_value(lambda: request(f"{APP}/jobs"), lambda rows: any(row["id"] == f"{prefix}_urgent" and row["state"] == "SUBMITTED" for row in rows),
                "urgent work passes held bulk backlog")
    request(f"{APP}/limits", {"workload": "BULK", "perSecond": 1, "perDay": 2}, OPERATOR)
    rows = await_value(lambda: request(f"{APP}/jobs"),
                       lambda rows: sum(row["id"].startswith(prefix + "_bulk_") and row["state"] == "SUBMITTED" for row in rows) == 2,
                       "two-instance allowance ceiling")
    assert sum(row["workload"] == "BULK" for row in request(f"{APP}/limits")) == 2
    # Concurrent dispatchers need not finish jobs in enqueue order. Inspect a protected job that actually used the allowance.
    submitted = next(row for row in rows if row["id"].startswith(prefix + "_bulk_") and row["state"] == "SUBMITTED")
    proof = request(f"{APP}/archive-proof?id={submitted['id']}")
    assert proof["attemptId"] == submitted["submitted_attempt_id"], proof
    assert proof["sameBytes"] and proof["verification"] == "VERIFIED" and proof["readable"], proof
    return proof


def prove_primary_recovery_and_protected_archive(prefix):
    request("http://urgent-a:8025/control", {"online": False, "dropConnections": True})
    before_b = len(request("http://urgent-b:8025/stats")["messages"])
    request(f"{APP}/jobs?id={prefix}_failover", {})
    await_value(lambda: request(f"{APP}/jobs"), lambda rows: any(row["id"] == f"{prefix}_failover" and row["state"] == "SUBMITTED" for row in rows), "approved failover")
    assert len(request("http://urgent-b:8025/stats")["messages"]) == before_b + 1
    request("http://urgent-a:8025/control", {"online": True})
    # The configured one-second reconsideration interval is intentional behavior, not an asserted SMTP performance threshold.
    due = time.monotonic() + 1.2
    await_value(time.monotonic, lambda now: now >= due, "primary reconsideration becomes due")
    before_a = len(request("http://urgent-a:8025/stats")["messages"])
    request(f"{APP}/jobs?id={prefix}_protected&scenario=protected", {})
    await_value(lambda: request(f"{APP}/jobs"), lambda rows: any(row["id"] == f"{prefix}_protected" and row["state"] == "SUBMITTED" for row in rows), "protected archived submission")
    assert len(request("http://urgent-a:8025/stats")["messages"]) == before_a + 1
    proof = request(f"{APP}/archive-proof?id={prefix}_protected")
    assert proof["sameBytes"] and proof["verification"] == "VERIFIED" and proof["readable"], proof
    return proof


def prove_deferred_job_uses_submitted_copy(prefix):
    # Each of the two dispatchers has one worker and one waiting place on its urgent route.
    # Hold both workers at DATA. At least one of five protected jobs must be deferred.
    jobs = {f"{prefix}_defer_{index}" for index in range(5)}
    for relay in ("urgent-a", "urgent-b"):
        request(f"http://{relay}:8025/control", {"blocked": True})
    try:
        for job in sorted(jobs):
            request(f"{APP}/jobs?id={job}&scenario=protected", {})
        attempts = await_value(lambda: request(f"{APP}/attempts"),
                               lambda rows: any(row["request_id"] in jobs and row["submission"] == "NO_RECEIPT" for row in rows),
                               "a full queue leaves an archived attempt without a receipt")
        deferred = next(row for row in attempts if row["request_id"] in jobs and row["submission"] == "NO_RECEIPT")
    finally:
        for relay in ("urgent-a", "urgent-b"):
            request(f"http://{relay}:8025/control", {"blocked": False})

    rows = await_value(lambda: request(f"{APP}/jobs"),
                       lambda rows: sum(row["id"] in jobs and row["state"] == "SUBMITTED" for row in rows) == len(jobs),
                       "all five jobs finish, including the deferred job")
    job = next(row for row in rows if row["id"] == deferred["request_id"])
    proof = request(f"{APP}/archive-proof?id={job['id']}")
    assert proof["attemptId"] == job["submitted_attempt_id"] != deferred["id"], proof
    assert proof["sameBytes"] and proof["sha256"] != deferred["sha256"], proof


def result_write_failed_for(events, request_id):
    return any(row["kind"] == "RESULT_WRITE_FAILED" and f"requestId={request_id};" in row["detail"] for row in events)


def prove_failed_result_storage_is_visible(request_id):
    request(f"{APP}/observer-failure", {"enabled": True}, OPERATOR)
    request("http://app-second:8080/observer-failure", {"enabled": True}, OPERATOR)
    try:
        request(f"{APP}/jobs?id={request_id}&scenario=protected", {})
        await_value(lambda: request(f"{APP}/events"), lambda rows: result_write_failed_for(rows, request_id),
                    "failed result storage is visible for this job, not an earlier experiment")
        rows = await_value(lambda: request(f"{APP}/jobs"),
                           lambda jobs: any(job["id"] == request_id and job["state"] == "SUBMITTED" for job in jobs),
                           "the submission is recorded independently of the observer")
        submitted = next(row for row in rows if row["id"] == request_id)
        proof = request(f"{APP}/archive-proof?id={request_id}")
        assert proof["attemptId"] == submitted["submitted_attempt_id"] and proof["sameBytes"], proof
        for scenario, status, accepted in (("partial", "PARTIALLY_ACCEPTED", "reader@example.test"), ("unknown", "UNKNOWN", "")):
            held_id = request_id + "_" + scenario
            request(f"{APP}/jobs?id={held_id}&scenario={scenario}", {})
            jobs = await_value(lambda: request(f"{APP}/jobs"),
                               lambda rows: any(job["id"] == held_id and job["state"] == "HELD" for job in rows),
                               "the dispatcher keeps held attempts even if the observer fails")
            held = next(job for job in jobs if job["id"] == held_id)
            assert held["submission"] == status and held["accepted"] == accepted, held
            assert held["held_attempt_id"] and held["failure_type"] and not held["submitted_attempt_id"], held
            events = await_value(lambda: request(f"{APP}/events"), lambda rows: result_write_failed_for(rows, held_id),
                                 "the held attempt also lost its archive observation")
            assert any(event["kind"] == "RESULT_WRITE_FAILED" and f"attemptId={held['held_attempt_id']};" in event["detail"]
                       for event in events), events
    finally:
        request(f"{APP}/observer-failure", {"enabled": False}, OPERATOR)
        request("http://app-second:8080/observer-failure", {"enabled": False}, OPERATOR)


def handoff():
    prefix = uuid.uuid4().hex[:10]
    id = "happy_" + prefix
    verify_protected_handoff(id)
    if os.environ.get("HANDOFF_MODE") != "rabbitmq":
        verify_uncertain_and_refused_http_handoffs(prefix)
    else:
        previous = request("http://gateway:8080/dead-letters")["count"]
        request("http://gateway:8080/poison-package", {})
        await_value(lambda: request("http://gateway:8080/dead-letters"), lambda evidence: evidence["count"] > previous,
                    "this invalid broker package is retained for review")
    print(json.dumps({"pattern": "custom-handoff", "mode": os.environ.get("HANDOFF_MODE", "https"),
                      "smtpServer": False, "preparedProtectionVerified": True, "duplicateSuppressed": True, "smtpAcceptance": "UNKNOWN"}), flush=True)


def verify_protected_handoff(id):
    request(f"{APP}/jobs?id={id}", {})
    request(f"{APP}/jobs?id={id}", {})
    packages = await_value(lambda: request("http://gateway:8080/packages"), lambda rows: any(row["id"] == id for row in rows), "non-SMTP consumer processes package")
    result = request(f"{APP}/jobs?id={id}")
    assert result["completed"] and result["smtpAcceptance"] == "UNKNOWN", result
    matching = [row for row in packages if row["id"] == id]
    assert len(matching) == 1 and matching[0]["signature"] == "VERIFIED" and matching[0]["decrypted"]
    assert "archive@example.test" in matching[0]["recipients"]


def verify_uncertain_and_refused_http_handoffs(prefix):
    request(f"{APP}/jobs?id=unknown_{prefix}", {})
    assert request(f"{APP}/jobs?id=unknown_{prefix}")["state"] == "HELD"
    await_value(lambda: request("http://gateway:8080/packages"),
                lambda rows: any(row["id"] == "unknown_" + prefix for row in rows), "lost confirmation retains accepted package")
    request(f"{APP}/jobs?id=reject_{prefix}", {})
    assert request(f"{APP}/jobs?id=reject_{prefix}")["state"] == "HELD"


def aws_local():
    id = uuid.uuid4().hex
    request(f"{APP}/jobs?id={id}", {})
    request(f"{APP}/jobs?id={id}", {})
    rows = await_value(lambda: request(f"{APP}/jobs"), lambda rows: any(row["jobId"] == id and row["status"] == "SUBMITTED" for row in rows), "SQS worker submits once")
    row = next(row for row in rows if row["jobId"] == id)
    proof = request(f"{APP}/archive-proof?id={id}")
    assert proof["sha256"] == row["archiveSha256"] and proof["verification"] == "VERIFIED" and proof["readable"], proof
    verify_out_of_order_ses_feedback(id)
    verify_unsafe_aws_replays_are_held(id)
    previous = request(f"{APP}/queue-evidence")["feedbackDeadLetters"]
    request(f"{APP}/reports", {"eventType": "Delivery", "mail": {"tags": {"sjm_attempt": ["unknown-job"]}, "destination": ["reader@example.test"]}})
    await_value(lambda: request(f"{APP}/queue-evidence"), lambda queues: queues["feedbackDeadLetters"] > previous,
                "this uncorrelated feedback is retained in the DLQ")
    print(json.dumps({"pattern": "aws-correspondence", "lane": "local-contract-fixtures", "protectedArchive": proof,
                      "duplicateSubmissionPrevented": True, "outOfOrderFeedbackPreserved": True,
                      "uncertainSubmissionHeld": True, "uncorrelatedFeedbackRetained": True}), flush=True)


def verify_out_of_order_ses_feedback(id):
    event = {"eventType": "DeliveryDelay", "mail": {"messageId": "synthetic-ses-id", "destination": ["reader@example.test"], "tags": {"sjm_attempt": [id]}}}
    request(f"{APP}/reports", event)
    request(f"{APP}/reports", event)
    await_value(lambda: request(f"{APP}/jobs"), lambda rows: any(row["jobId"] == id and row["delivery"] == "DELAYED" for row in rows), "delayed event")
    event["eventType"] = "Delivery"
    request(f"{APP}/reports", event)
    await_value(lambda: request(f"{APP}/jobs"), lambda rows: any(row["jobId"] == id and row["delivery"] == "DELIVERED" for row in rows), "delivery event")
    event["eventType"] = "DeliveryDelay"
    event["syntheticOrder"] = "late"
    request(f"{APP}/reports", event)
    rows = await_value(lambda: request(f"{APP}/jobs"), lambda rows: any(row["jobId"] == id and len(row["events"]) == 3 for row in rows), "duplicate and out-of-order evidence")
    assert next(row for row in rows if row["jobId"] == id)["delivery"] == "DELIVERED"
    assert len([item for item in request("http://smtp-a:8025/stats")["messages"] if item["messageId"] == f"<{id}@correspondence.example.test>"]) == 1


def verify_unsafe_aws_replays_are_held(id):
    for label, recipient, status, captures in (("uncertain", "lost", "UNKNOWN", 1), ("rejected", "reject", "REJECTED", 0)):
        attempt = id + "_" + label
        for _ in range(2):
            request(f"{APP}/jobs?id={attempt}&recipient={recipient}@example.test", {})
        held = await_value(lambda: request(f"{APP}/jobs"),
                           lambda jobs: any(job["jobId"] == attempt and job["status"] == "HELD" for job in jobs), "unsafe replay held")
        assert next(job for job in held if job["jobId"] == attempt)["smtpStatus"] == status
        assert len([item for item in request("http://smtp-a:8025/stats")["messages"]
                    if item["messageId"] == f"<{attempt}@correspondence.example.test>"]) == captures


if __name__ == "__main__":
    await_value(lambda: request(f"{APP}/health"), lambda state: state["status"] == "UP", "application readiness", 180)
    {"relaydesk": relaydesk, "polar-meridian": polar, "custom-handoff": handoff, "aws-correspondence": aws_local}[os.environ["PATTERN"]]()
