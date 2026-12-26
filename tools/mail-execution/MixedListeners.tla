----------------------------- MODULE MixedListeners -----------------------------
\* One worker, one connection, two continuously interested outboxes.
\* A shared check can sample the busy connection, then publish its
\* answer after the connection has returned. An offer owns no place.
CONSTANTS Fault, Outside, Stall
VARIABLES next, orders, bulk, signalled, sameRoute, lost, unsupported
vars == <<next, orders, bulk, signalled, sameRoute, lost, unsupported>>
Init == /\ next = "Orders" /\ orders = "idle" /\ bulk = "idle"
        /\ signalled = FALSE /\ sameRoute = TRUE /\ lost = FALSE /\ unsupported = FALSE

\* Outside holds the connection throughout the full-pool control. In the
\* mixed service check only the current sender can own the connection.
WorkerFree == /\ orders \notin {"checking","sending","waiting"}
              /\ bulk \notin {"sending","waiting","cleanup","observed"}
Room == ~Outside /\ bulk # "sending" /\ orders # "sending" /\ ~lost
OrderTurn == orders \in {"idle","ready"} \/ (orders \in {"busy","forgotten"} /\ signalled)
Published == orders = "busy" /\ signalled /\ Fault # "late"
             /\ (sameRoute \/ Fault = "stale") /\ (Room \/ Fault = "signal")
CanOffer == orders = "ready" \/ Published

\* One decision visits Orders before passing to Bulk. An unanswered
\* read never holds the worker or keeps the other source from trying.
VisitOrders ==
    /\ WorkerFree /\ next = "Orders" /\ OrderTurn
    /\ next' = "Bulk"
    /\ orders' = IF CanOffer THEN "queued" ELSE "reading"
    /\ unsupported' = (unsupported \/ (Published /\ (~Room \/ ~sameRoute)))
    /\ signalled' = FALSE
    /\ UNCHANGED <<bulk,sameRoute,lost>>
VisitBulk ==
    /\ WorkerFree /\ bulk = "idle"
    /\ (next = "Bulk" \/ ~OrderTurn)
    /\ ~(Fault = "block" /\ orders = "reading")
    /\ bulk' = "queued" /\ next' = "Orders"
    /\ UNCHANGED <<orders,signalled,sameRoute,lost,unsupported>>
VisitAgain ==
    /\ WorkerFree /\ next = "Bulk" /\ bulk # "idle" /\ OrderTurn
    /\ next' = "Orders"
    /\ UNCHANGED <<orders,bulk,signalled,sameRoute,lost,unsupported>>
Inspect == VisitOrders \/ VisitBulk \/ VisitAgain

Sample ==
    /\ ~Stall /\ orders = "reading"
    /\ orders' = IF Room THEN "available" ELSE "full"
    /\ UNCHANGED <<next,bulk,signalled,sameRoute,lost,unsupported>>
Publish ==
    /\ orders \in {"available","full"}
    /\ orders' = IF orders = "available" THEN "ready" ELSE "busy"
    /\ signalled' = (signalled /\ Fault # "drop")
    /\ UNCHANGED <<next,bulk,sameRoute,lost,unsupported>>

\* Each queued executor task can start first. Only the running task
\* joins FIFO. A waiting task gets the returning place before a new offer.
StartOrders ==
    /\ orders = "queued"
    /\ orders' = IF WorkerFree THEN "checking" ELSE "waiting"
    /\ UNCHANGED <<next,bulk,signalled,sameRoute,lost,unsupported>>
StartBulk ==
    /\ bulk = "queued"
    /\ bulk' = IF WorkerFree THEN "sending" ELSE "waiting"
    /\ UNCHANGED <<next,orders,signalled,sameRoute,lost,unsupported>>
Check ==
    /\ orders = "checking"
    /\ orders' = IF (Room /\ sameRoute) \/ Fault = "skip" THEN "sending" ELSE "idle"
    /\ bulk' = IF orders' = "idle" /\ bulk = "waiting" THEN "sending" ELSE bulk
    /\ UNCHANGED <<next,signalled,sameRoute,lost,unsupported>>
ReturnOrders ==
    /\ orders = "sending" /\ orders' = "idle"
    /\ bulk' = IF bulk = "waiting" THEN "sending" ELSE bulk
    /\ signalled' = TRUE
    /\ UNCHANGED <<next,sameRoute,lost,unsupported>>
\* A lease can return while the worker is still completing the send.
\* A pool-only listener can then inspect the same eligible route.
ReturnLease ==
    /\ bulk = "sending" /\ ~Outside
    /\ bulk' = "cleanup" /\ signalled' = TRUE
    /\ UNCHANGED <<orders,next,sameRoute,lost,unsupported>>
NotifyPeer ==
    /\ bulk = "cleanup" /\ orders = "busy" /\ sameRoute /\ Room /\ ~Stall
    /\ bulk' = "observed"
    /\ orders' = IF Fault = "erase" THEN "forgotten" ELSE orders
    /\ UNCHANGED <<next,signalled,sameRoute,lost,unsupported>>
ReturnBulk ==
    /\ bulk \in {"sending","cleanup","observed"} /\ bulk' = "idle"
    /\ orders' = IF orders = "waiting" THEN "checking" ELSE orders
    /\ signalled' = (signalled \/ bulk = "sending")
    /\ UNCHANGED <<next,sameRoute,lost,unsupported>>

\* A different sender may take the last room after the offer, or
\* recovery may change which route the application can use.
Compete ==
    /\ orders = "queued" /\ ~lost /\ Room
    /\ lost' = TRUE
    /\ UNCHANGED <<next,orders,bulk,signalled,sameRoute,unsupported>>
ChangeRoute ==
    /\ orders \in {"full","busy","queued"} /\ sameRoute
    /\ sameRoute' = FALSE /\ signalled' = TRUE
    /\ UNCHANGED <<next,orders,bulk,lost,unsupported>>
Step == Inspect \/ Sample \/ Publish \/ StartOrders \/ StartBulk \/ Check \/ ReturnOrders \/ ReturnBulk
        \/ ReturnLease \/ NotifyPeer
Adverse == Step \/ Compete \/ ChangeRoute
Run == Init /\ [][Step]_vars /\ WF_vars(Inspect) /\ WF_vars(Sample) /\ WF_vars(Publish)
       /\ WF_vars(StartOrders) /\ WF_vars(StartBulk) /\ WF_vars(Check)
       /\ WF_vars(ReturnOrders) /\ WF_vars(ReturnBulk)
Safety == Init /\ [][Adverse]_vars
OrderProgress == []<>(orders = "sending")
BulkProgress == []<>(bulk = "sending")
OnePlace == ~(orders \in {"sending","checking"} /\ bulk = "sending")
Authorized == orders = "sending" => (~Outside /\ ~lost /\ sameRoute)
EligibleOffer == ~unsupported
KeepOpening == [][(orders = "full" /\ signalled /\ Publish) => signalled']_vars
SiblingKeepsTurn == orders # "forgotten"
NoSibling == bulk # "observed"
NoLateRefresh == ~(orders = "full" /\ signalled)
NoPublishedTurn == ~(orders = "busy" /\ signalled /\ next = "Orders" /\ Room /\ WorkerFree)
=============================================================================
