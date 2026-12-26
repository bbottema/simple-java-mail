"""Compare an independent Jakarta Mail provider with the submission evidence rules."""
from execution_trace import require
from scenarios import Case, Profile, Specification

SPEC = Specification("ProviderEvidence", ("ProviderEvidence",), "EvidenceInit", "evidenceVars", "[Step]_evidenceVars",
                     "OwnReceipt FreshEntry RetryOnlyRefusal", "CleanupStopsReplay AcceptanceSurvives")

EVENTS = {
    "limit": ("", [("Limit", None)]),
    "release": ("", [("Release(TRUE)", None)]),
    "fail-close": ("", [("Release(FALSE)", None)]),
    "finish": ("outcome", [("Terminal", "Result")]),
}
for key, code in (("accept", "ACCEPTED"), ("refuse", "451"), ("unknown", "UNKNOWN"),
                  ("partial", "PARTIALLY_ACCEPTED"), ("throw", "none")):
    EVENTS[key] = ("", [("Enter", None), (f'Reply("{code}")', None)])
for key, kind in (("reconnect-failed", "reconnect"), ("foreign", "foreign"), ("cancel", "cancel")):
    EVENTS[key] = ("", [(f'BeforeEntry("{kind}")', None)])

PROVIDER = Profile(SPEC, "correct", {"attempts": 3}, {"Attempts": 3, "Variant": "correct"},
                   "evidence", "ProviderEvidenceTest", ("sender", "provider"), EVENTS)


def cases():
    for name, sequence, rule, control in (
        ("accepted", "accept release", "AcceptanceSurvives", "Safety"),
        ("accepted-close", "accept fail-close", "AcceptanceSurvives", "Safety"),
        ("partial", "partial release", "RetryOnlyRefusal", "Safety"),
        ("unknown", "unknown release", "RetryOnlyRefusal", "Replay"),
        ("partial-close", "partial fail-close", "CleanupStopsReplay", "Safety"),
        ("unknown-close", "unknown fail-close", "CleanupStopsReplay", "Safety"),
        ("retry-accepted-close", "refuse release accept fail-close", "AcceptanceSurvives", "Safety"),
        ("retry-throw-close", "refuse release throw fail-close", "CleanupStopsReplay", "Safety"),
        ("refused-close", "refuse fail-close", "CleanupStopsReplay", "Cleanup"),
        ("retry-accepted", "refuse release accept release", "FreshEntry", "Safety"),
        ("retry-partial", "refuse release partial release", "FreshEntry", "Safety"),
        ("retry-unknown", "refuse release unknown release", "FreshEntry", "Safety"),
        ("retry-connect", "refuse release reconnect-failed", "OwnReceipt", "Safety"),
        ("retry-throw", "refuse release throw release", "FreshEntry", "Stale"),
        ("retry-foreign", "refuse release foreign", "OwnReceipt", "Safety"),
        ("foreign", "foreign", "OwnReceipt", "Foreign"),
        ("cancel", "cancel", "OwnReceipt", "Safety"),
        ("limit-cancel", "limit cancel", "OwnReceipt", "Safety"),
        ("retry-cancel", "refuse release cancel", "OwnReceipt", "Safety"),
        ("limit-retry-cancel", "limit refuse release cancel", "OwnReceipt", "Safety"),
    ):
        yield Case("provider-" + name, "ProviderEvidence-" + control, rule, PROVIDER, "submission " + name,
                   sequence + " finish")


def inputs_from_trace(case, trace):
    # The stale control ends at re-entry. Throw there to expose the stale
    # receipt to a caller without contributing a second receipt.
    controls = {
        "Foreign": (["BeforeEntry foreign"], "foreign"),
        "Replay": (["Enter", "Reply UNKNOWN", "Release True"], "unknown release"),
        "Cleanup": (["Enter", "Reply 451", "Release False"], "refuse fail-close"),
        "Stale": (["Enter", "Reply 451", "Release True", "Enter"], "refuse release throw release"),
    }
    source = case.source.removeprefix("ProviderEvidence-")
    require(source in controls, f"unsupported provider control {source}")
    actions, inputs = controls[source]
    require(trace.actions == actions, f"{case.id}: unexpected provider inputs {trace.actions}")
    return [*inputs.split(), "finish"]
