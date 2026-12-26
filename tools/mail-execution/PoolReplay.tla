------------------------- MODULE PoolReplay -------------------------
EXTENDS PoolCheck

Checked == IF lookup.holder = "grant" THEN "checking" ELSE "missing"
Claimed == IF lookup.holder = "successor" THEN "reserved" ELSE "lost"
AtReply == IF lookup.notified THEN "entered" ELSE "skipped"
Called == IF lookup.notified THEN "entered" ELSE "quiet"

\* An empty source ignores changes to the pool. A fresh application wake
\* can ask again. No external reply forces the listener to request a check.
NotifyPool == IF lookup.phase \notin {"done","expired","empty"} THEN Signal ELSE UNCHANGED poolVars
PositiveRead == IF Inspect THEN Answer("room") ELSE UNCHANGED poolVars
FinishRead == IF lookup.notified THEN Empty ELSE UNCHANGED poolVars
=====================================================================
