"""A producer can wake just before, during or after the dispatcher's last empty pass."""
from execution_trace import require
from scenarios import Case, Profile, Specification

SCAN = Specification("Inspection", ("Inspection",), "Init", "vars", "[Next]_vars",
                     "OneInspector WakeStillOwned", "WakeQueuesSource OfferOnVisit")
EMPTY = [("Begin", None), ("Visit", None), ("Visit", None)]


def wake(observation=None):
    return [('Wake("billing")', None), ('Post("billing")', observation)]


ACTIONS = {
    "request": ("scheduled", [("Nudge", "Pending")]),
    "again": ("coalesced", [("Nudge", "Pending")]),
    "wake": ("pending", wake("Pending")),
    "empty": ("empty", [*EMPTY, ("EndEmpty", "Pending")]),
    "during": ("pending", [*EMPTY, *wake(), ("EndEmpty", "Pending")]),
    "twice": ("pending", [*EMPTY, *wake(), *wake(), ("EndEmpty", "Pending")]),
    "offer": ("callback", [("Begin", None), ("Visit", "offered")]),
    "settle": ("settled", [*EMPTY, ("EndEmpty", "Pending")]),
}
PROFILE = Profile(SCAN, "correct", {"listeners": 2}, {"Variant": "correct"}, "inspection",
                  "InspectionHandoffTest", ("billing", "orders"), ACTIONS)


ROTATION = Specification("DispatchAdmissionJoin", ("Dispatch", "DispatchAdmissionJoin"),
                         "BeginJoin", "allVars", "[Advance]_allVars", "NoOverlap", "OfferNamesListener")
GRANTS = Profile(ROTATION, "correct", {"listeners": 2, "places": 1},
                 {"Limit": 1, "Variant": "fifo", "Fault": "none"},
                 "dispatch-admission", "DispatchAdmissionJoinTest", ("Billing", "Orders"), {
                     "offer": ("first", [("Visit", "last")]),
                     "hold": ("owner", [("StartTask(last)", "holder")]),
                     "visit": ("", [("Visit", None)]),
                     "release": ("returned", [("ReturnPlace(holder)", "holder"), ("Publish", None)]),
                     "next": ("next", [("Visit", "last")]),
                 })


ALARM = Specification("ListenerAlarm", ("ListenerAlarm",), "Init", "vars", "[Step]_vars",
                      "EmptyStaysAsleep PreserveDeadline WaitingListenerNotified")
DUE = Profile(ALARM, "correct", {"listeners": 2}, {"Fault": "none", "Later": False, "Empty": False},
              "listener-alarm", "ListenerContinuityTest", ("first", "second"), {
                  "due": ("before", [('Tick', 'IF published THEN "early" ELSE "quiet"')]),
                  "timer": ("", [("Fire", None)]),
                  "resume": ("", [("Replace", None)]),
                  "drain": ("after", [('Inspect', 'IF published THEN "both" ELSE "missed"')]),
              })

MEMBERSHIP = Specification("ListenerRotation", ("ListenerRotation",), "Init", "vars", "[Step]_vars", "SameSources SkipPaused")


def replacing(paused):
    return Profile(MEMBERSHIP, "correct", {"listeners": 4, "places": 1}, {"Fault": "none", "Paused": paused},
                   "listener-rotation", "ListenerContinuityTest", ("Billing", "Previous", "Orders", "Replacement"), {
                       "hold": ("first", [("Visit", "offered")]),
                       "visit": ("", [("Visit", None)]),
                       "add-paused" if paused else "add-active": ("", [("Add", None)]),
                       "retire": ("", [("Retire", None)]),
                       "return": ("gate", [("Return", 'IF busy THEN "busy" ELSE "free"')]),
                       "offer": ("next", [("Visit", "offered")]),
                   })


MIXED = Specification("MixedListeners", ("MixedListeners",), "Init", "vars", "[Adverse]_vars",
                      "OnePlace Authorized EligibleOffer", "KeepOpening")
MIXED_TURNS = Profile(MIXED, "correct", {"places": 1, "connections": 1},
                      {"Fault": "none", "Outside": False, "Stall": False},
                      "mixed-listeners", "MixedListenerReplayTest", ("Orders", "Bulk", "borrower"), {
                          "start": ("first", [("VisitOrders", None), ("VisitBulk", 'IF bulk = "queued" THEN "Bulk" ELSE "none"')]),
                          "hold": ("held", [("StartBulk", 'IF WorkerFree \\/ Room THEN "free" ELSE "both"')]),
                          "read": ("", [("Sample", None)]),
                          "publish": ("", [("Publish", None)]),
                          "release": ("returned", [("ReturnBulk", 'IF WorkerFree /\\ Room THEN "both" ELSE "held"')]),
                          "offer": ("next", [("VisitOrders", 'IF orders = "queued" THEN "Orders" ELSE "none"')]),
                          "lose": ("", [("Compete", None)]),
                          "restrict": ("", [("ChangeRoute", None)]),
                          "run": ("handler", [("StartOrders", None), ("Check", 'IF orders = "sending" THEN "entered" ELSE "skipped"')]),
                      })


def cases():
    return [
        Case("listener-mixed-return", "MixedListeners-OfferReach", "OrderProgress", MIXED_TURNS,
             "one-place mixed busy", "start hold read publish release offer run"),
        Case("listener-mixed-during", "MixedListeners-Drop", "KeepOpening", MIXED_TURNS,
             "one-place mixed late-reply", "start hold read release publish offer run"),
        Case("listener-mixed-lose", "MixedListeners-Safety", "Authorized", MIXED_TURNS,
             "one-place mixed lost-opening", "start hold read publish release offer lose run"),
        Case("listener-mixed-restrict", "MixedListeners-Safety", "Authorized", MIXED_TURNS,
             "one-place mixed restricted", "start hold read publish release offer restrict run"),
        Case("listener-due-resume", "ListenerAlarm-Due", "DueRefresh", DUE,
             "deadline replacement", "due resume drain"),
        Case("listener-due-timer", "ListenerAlarm-Due", "DueRefresh", DUE,
             "deadline delivery", "due timer resume drain"),
        Case("listener-retire-active", "ListenerRotation-Active", "EachOffered", replacing(False),
             "membership active", "hold visit add-active visit retire return offer"),
        Case("listener-retire-paused", "ListenerRotation-Paused", "EachOffered", replacing(True),
             "membership paused", "hold visit add-paused visit retire return offer"),
        Case("join-dispatch-opening", "DispatchAdmissionJoin-Spend", "BothOffered", GRANTS,
             "one-place between-visits", "offer hold visit release visit next", "cycle"),
        Case("join-dispatch-before", "DispatchAdmissionJoin-Progress", "BothOffered", GRANTS,
             "one-place before-scan", "offer hold release next"),
        Case("join-dispatch-after", "DispatchAdmissionJoin-Progress", "BothOffered", GRANTS,
             "one-place after-scan", "offer hold visit visit release next"),
        Case("inspection-during", "Inspection-Lost", "WakeStillOwned", PROFILE,
             "last-read wake", "request during offer settle"),
        Case("inspection-coalesced", "Inspection-Double", "OneInspector", PROFILE,
             "queued repeat", "request again wake offer settle"),
        Case("inspection-after", "Inspection-Safety", "WakeStillOwned", PROFILE,
             "idle wake", "request empty wake offer settle"),
        Case("inspection-repeated", "Inspection-Safety", "OneInspector", PROFILE,
             "last-read repeat", "request twice offer settle"),
    ]


def inputs_from_trace(case, trace):
    if case.model == "MixedListeners":
        prefix = ["VisitOrders", "VisitBulk", "StartBulk", "Sample"]
        if case.source == "MixedListeners-Drop":
            require(trace.actions == prefix + ["ReturnBulk", "Publish"], "expected a return before the busy reply")
            return ["start", "hold", "read", "release", "publish", "offer", "run"]
        require(case.source == "MixedListeners-OfferReach" and trace.actions == prefix + ["Publish", "ReturnBulk"],
                "expected the busy reply before return")
        return ["start", "hold", "read", "publish", "release", "offer", "run"]
    if case.source == "DispatchAdmissionJoin-Spend":
        # The cycle can start at any edge. Normalize the two symmetric outboxes
        # to the first actual offer. Never take the winning listener from TLC's faulty run.
        loop = trace.loop
        require(loop and loop["kind"] == "cycle", "expected recurring bypass")
        cycle = trace.actions[loop["target"] - 1:] + [loop["action"]]
        turns = [step for step in cycle if step != "Publish"]
        require(turns and len(turns) % 4 == 0 and "Publish" in cycle, "incomplete opening cycle")
        for owner in ("Billing", "Orders"):
            pattern = [f"StartTask {owner}", "Visit", f"ReturnPlace {owner}", "Visit"] * (len(turns) // 4)
            if any(turns[i:] + turns[:i] == pattern for i in range(4)):
                return ["offer", "hold", "visit", "release", "visit", "next"]
        raise ValueError("the place must return between visits to the same pair of listeners")
    # The control identifies the timing of the producer. Only the correct
    # model decides if there is another pass and which callback receives it.
    if case.source == "Inspection-Lost":
        require(trace.actions == ["Nudge", "Begin", "Visit", "Visit", "Wake billing", "Post billing", "EndEmpty"],
                "expected the wake after both reads and before returning the cursor")
        return ["request", "during", "offer", "settle"]
    require(case.source == "Inspection-Double" and trace.actions == ["Nudge", "Nudge"],
            "expected two requests before the first worker starts")
    return ["request", "again", "wake", "offer", "settle"]
