"""A sleeping waiter need not have run for its withdrawal to become visible."""
from execution_trace import require
from scenarios import Case, Profile, Specification


HANDOFF = Specification("AdmissionHandoff", ("Admission", "AdmissionHandoff"), "HandoffInit", "handoffVars",
                        "[HandoffNext]_handoffVars",
                        "Conservation Fifo NoHiddenOpening RespectWaiters SparePublished OneOfferPerPlace")

# The controller allows one waiter to take a place. Its identity comes from
# Admission.Allocate and the competing callers, never from the fixture.
OCCUPY = [("Occupy", None), ("HoldFirst", None)]
CLAIM = [("GrantNext", None), ("ClaimWinner", "Winner")]
FIFO = Profile(HANDOFF, "correct", {"places": 1}, {"Places": 1, "Variant": "correct"},
               "live-fifo", "AdmissionHandoffTest", ("billing", "orders", "direct", "newcomer"), {
                   "join": ("", OCCUPY + [("WaitBilling", None)]),
                   "queue-direct": ("", [("WaitDirect", None)]),
                   "withdraw": ("", [("CloseBilling", None)]),
                   "release": ("immediate", [("ReturnWorker", None), ("TryNow", "immediate")]),
                   "first": ("first", CLAIM),
                   "second": ("second", [("ReturnNext", None), *CLAIM]),
                   "orders": ("successor", [("LeaveIfHeld", None), ("RegisterOrders", None), ("EnterOrders", "Successor")]),
               })
SPARE = Profile(HANDOFF, "correct", {"places": 2}, {"Places": 2, "Variant": "correct"},
                "spare", "AdmissionHandoffTest", ("direct", "billing"), {
                    "fill": ("initial", OCCUPY + [("Inspect", "OfferCount"), ("CoverSpare", None), ("HoldSecond", None)]),
                    "join": ("", [("WaitBilling", None)]),
                    "release": ("before", [("ReturnWorker", None), ("ReturnSecond", "BeforeClaim")]),
                    "claim": ("publication", [("GrantNext", None), ("ClaimWinner", "Publication")]),
                    "offer": ("offers", [("Inspect", "OfferCount")]),
                    "enter": ("entries", [("JoinSibling", None), ("ClaimSibling", "TwoHeld")]),
                    "close": ("returned", [("ReturnBilling", None), ("CloseOffers", "TwoFree")]),
                })


def cases():
    return [
        Case("fifo-live-alone", "AdmissionHandoff-Jump", "RespectWaiters", FIFO, "live newcomer",
             "join release first orders"),
        Case("fifo-withdraw-alone", "AdmissionHandoff-Stale", "NoHiddenOpening", FIFO, "withdrawn newcomer",
             "join withdraw release orders"),
        Case("fifo-live-successor", "AdmissionHandoff-Safety", "RespectWaiters", FIFO, "live successor newcomer",
             "join queue-direct release first second orders"),
        Case("fifo-withdraw-successor", "AdmissionHandoff-Safety", "RespectWaiters", FIFO, "withdrawn successor newcomer",
             "join queue-direct withdraw release first orders"),
        Case("spare-opening", "AdmissionHandoff-Silent", "SparePublished", SPARE, "opening parallel held outstanding",
             "fill join release claim offer enter close"),
    ]


def inputs_from_trace(case, trace):
    # The controls end at the first incorrect decision. Extend through the
    # next live caller or the next pair of grants to check reuse as well.
    events = trace.actions
    require(events[:2] == ["Occupy", "HoldFirst"], "expected an incumbent")
    if case.source == "AdmissionHandoff-Silent":
        require(events[2:] == ["Inspect", "CoverSpare", "HoldSecond", "WaitBilling", "ReturnWorker",
                               "ReturnSecond", "GrantNext"], "expected spare opening after both returns")
        return ["fill", "join", "release", "claim", "offer", "enter", "close"]
    require(case.source in ("AdmissionHandoff-Stale", "AdmissionHandoff-Jump")
            and len(events) >= 5 and events[2] == "WaitBilling" and events[-2:] == ["ReturnWorker", "TryNow"],
            "expected competition before the waiter resumes")
    if events[3:-2] == ["CloseBilling"]:
        return ["join", "withdraw", "release", "orders"]
    require(not events[3:-2], "unexpected FIFO participants")
    return ["join", "release", "first", "orders"]
