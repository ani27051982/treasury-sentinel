# Author: Animesh Kumar Dubey
"""Looks into a held payment and gives advice. It never decides and it cannot act.

The steps form a LangGraph graph: evidence, then similar cases and liquidity side by side, then a
proposal, then the guard. No language model takes part, because a payment decision has to be explained
the same way each time: every sentence of the advice comes from a rule that can be read here. Each
step has a time limit, and one that fails leaves a visible gap instead of ending the investigation.
"""

from __future__ import annotations

import asyncio
import logging
import operator
from collections.abc import Callable
from concurrent.futures import ThreadPoolExecutor
from datetime import UTC, datetime, timedelta
from typing import Annotated, Any, TypedDict

from langgraph.errors import NodeError
from langgraph.graph import END, START, StateGraph
from langgraph.types import Command

from app.knowledge import Found, KnowledgeStore
from app.scenarios import Change, Day, simulate

log = logging.getLogger("treasury.investigation")
STEP_SECONDS = 5.0
SURE_ENOUGH = 0.6
ALIKE = 0.35
NO_USABLE_SCORE = {"SCORING_UNAVAILABLE", "HISTORY_UNAVAILABLE"}
NEXT_STEPS = {
    "NEW_BENEFICIARY": "Call the beneficiary back on a number from the contract",
    "NEW_COUNTRY": "Ask why this supplier is paid in another country now",
    "COUNTRY_RISK": "Check the beneficiary against the current sanctions lists",
    "UNUSUAL_AMOUNT": "Ask for the invoice and the purchase order",
    "LARGE_AMOUNT": "Ask for the invoice and the purchase order",
    "AMOUNT_LIMIT": "Ask for the invoice and the purchase order",
    "VELOCITY_HOUR": "Call the account owner and look at the other payments of this hour",
    "VELOCITY_DAY": "Look at the other payments of this day",
    "SHARED_BENEFICIARY": "Look at every payment to this beneficiary together",
    "OUTSIDE_HOURS": "Check whether a planned run or a person entered it",
    "BALANCE_PRESSURE": "Check the account's position and the next settlement window",
    "DAY_TOTAL": "Check the account's position and the next settlement window",
    "SCORING_UNAVAILABLE": "Compare it with earlier payments of this account by hand",
    "HISTORY_UNAVAILABLE": "Compare it with earlier payments of this account by hand",
}


class State(TypedDict, total=False):
    tenant: str
    case: dict[str, Any]
    evidence: list[str]
    documents: list[Found]
    cases: list[Found]
    liquidity: dict[str, Any] | None
    proposal: dict[str, Any]
    recommendation: dict[str, Any]
    gaps: Annotated[list[str], operator.add]


def _gather(state: State) -> State:
    case = state["case"]
    known = [reason["text"] for reason in case["reasons"]]
    if case["score"] is not None:
        known.insert(0, f"The model {case['modelVersion']} scores it {float(case['score']):.2f}")
    return {"evidence": known}


def _search(store: KnowledgeStore) -> Callable[[State], State]:
    def search(state: State) -> State:
        text = " ".join(reason["text"] for reason in state["case"]["reasons"])
        documents = store.search(state["tenant"], text, ["policy", "playbook"], 3)
        cases = store.search(state["tenant"], text, ["case"], 5)
        return {
            "documents": documents,
            "cases": [found for found in cases if found.similarity >= ALIKE],
        }

    return search


def _liquidity(state: State) -> State:
    """What releasing it tomorrow would do to the company's money."""
    case = state["case"]
    if not case["forecasts"]:
        return {"liquidity": None, "gaps": ["There is no liquidity forecast yet"]}
    amount, available = float(case["amountEur"]), float(case["availableEur"])
    # The forecasts are per currency. Only their moves are added up, in the share of this one.
    rate = amount / float(case["amount"])
    own = next((f for f in case["forecasts"] if f["currency"] == case["currency"]), None)
    if own is None:
        return {"liquidity": None, "gaps": [f"There is no forecast for {case['currency']}"]}
    # From the balance, so that tomorrow's move counts too. Forecasts stored by an older release lack it.
    start = float(own.get("balance", own["days"][0]["middle"])) * rate
    days = [
        Day(d["day"], *(available + float(d[line]) * rate - start for line in ("low", "middle", "high")))
        for d in own["days"]
    ]
    result = simulate(available, float(case["minimumEur"]), days, [Change(1, -amount, "released")])
    account = case["accountAvailableEur"]
    return {
        "liquidity": {
            "lowestHeadroomEur": result["lowestHeadroomEur"],
            "lowestDay": result["lowestDay"],
            "belowMinimum": bool(result["daysBelowMinimum"]),
            "shareOfAccount": None if not account else round(amount / max(float(account), 1.0), 3),
        }
    }


def _propose(state: State) -> State:
    """The score leads; decisions of people in similar cases move it by up to a third."""
    case = state["case"]
    codes = {reason["code"] for reason in case["reasons"]}
    score = None if case["score"] is None or codes & NO_USABLE_SCORE else float(case["score"])
    decided = [found for found in state.get("cases", []) if found.document.outcome in ("RELEASED", "REJECTED")]
    if score is None:
        return {"proposal": {"action": "ESCALATE", "confidence": 0.0, "risk": None, "alike": len(decided)}}
    risk = score
    if len(decided) >= 3:
        weight = sum(found.similarity for found in decided)
        rejected = sum(f.similarity for f in decided if f.document.outcome == "REJECTED") / weight
        risk = 0.67 * score + 0.33 * rejected
    liquidity = state.get("liquidity")
    if liquidity and liquidity["belowMinimum"]:
        risk = min(risk + 0.05, 1.0)
    action = "REJECT" if risk >= 0.8 else "RELEASE" if risk < 0.4 else "ESCALATE"
    confidence = min(abs(risk - 0.6) * 1.5 + 0.4, 1.0)
    return {
        "proposal": {
            "action": action,
            "confidence": round(confidence, 2),
            "risk": round(risk, 3),
            "alike": len(decided),
        }
    }


def _guard(state: State) -> State:
    """The advice only stands when it is sure, fresh and within the policies."""
    case, proposal = state["case"], state["proposal"]
    codes = {reason["code"] for reason in case["reasons"]}
    age = datetime.now(UTC) - datetime.fromisoformat(case["requestedAt"])
    release = proposal["action"] == "RELEASE"
    short = bool(state.get("liquidity") and state["liquidity"]["belowMinimum"])
    checks = [
        ("sure enough", proposal["confidence"] >= SURE_ENOUGH, f"Confidence {proposal['confidence']:.2f}"),
        ("complete evidence", not codes & NO_USABLE_SCORE and not state.get("gaps"),
         "; ".join(state.get("gaps", [])) or "Score, history and forecast were available"),
        ("fresh", age < timedelta(days=1), "The payment was asked for less than a day ago"
         if age < timedelta(days=1) else "The payment is older than a day, so things may have changed"),
        ("within the policies", not (release and codes & {"COUNTRY_RISK", "AMOUNT_LIMIT"}),
         "Payments of this kind are never released on a score alone"
         if release and codes & {"COUNTRY_RISK", "AMOUNT_LIMIT"} else "No policy stands against it"),
        ("enough money", not (release and short), "The company would fall below its minimum balance"
         if release and short else "The forecast does not stand against it"),
    ]  # fmt: skip
    failed = [name for name, passed, _ in checks if not passed]
    action = "ESCALATE" if failed else proposal["action"]
    steps = list(dict.fromkeys(NEXT_STEPS[code] for code in NEXT_STEPS if code in codes))[:4]
    return {
        "recommendation": {
            "action": action,
            "confidence": proposal["confidence"],
            "summary": _summary(action, proposal, state),
            "evidence": state["evidence"],
            "nextSteps": steps or ["Compare the payment with earlier ones of this account"],
            "documents": [_shown(found) for found in state.get("documents", [])],
            "similarCases": [_shown(found) for found in state.get("cases", [])],
            "liquidity": state.get("liquidity"),
            "checks": [{"name": name, "passed": passed, "detail": detail} for name, passed, detail in checks],
            "modelVersion": case["modelVersion"],
        }
    }


def _shown(found: Found) -> dict[str, Any]:
    d = found.document
    return {
        "id": d.id,
        "title": d.title,
        "text": d.body,
        "outcome": d.outcome,
        "similarity": found.similarity,
    }


def _summary(action: str, proposal: dict[str, Any], state: State) -> str:
    alike = proposal["alike"]
    before = f" People decided {alike} similar cases before." if alike else ""
    if action == "REJECT":
        return f"The signs point to a payment that should not leave.{before}"
    if action == "RELEASE":
        return f"There is an ordinary explanation, and similar payments were released.{before}"
    if proposal["risk"] is None:
        return "There is no usable score, so a person has to look at the payment itself."
    if state.get("gaps"):
        return f"Part of the evidence is missing, so this needs a closer look.{before}"
    return f"The signs do not settle it. Follow the next steps before you decide.{before}"


class Investigator:
    def __init__(self, store: KnowledgeStore, step_seconds: float = STEP_SECONDS) -> None:
        graph = StateGraph(State)
        # Its own threads: asyncio.run would wait for a step that is over its time in the shared ones.
        threads = ThreadPoolExecutor(4, thread_name_prefix="investigation")
        parts = {
            "evidence": _gather,
            "search": _search(store),
            "liquidity": _liquidity,
            "propose": _propose,
            "guard": _guard,
        }
        may_fail = {
            "search": ("propose", "The search for similar cases did not work"),
            "liquidity": ("propose", "The liquidity could not be worked out"),
        }
        for name, step in parts.items():
            options: dict[str, Any] = {"timeout": step_seconds}
            if name in may_fail:
                options["error_handler"] = _gap(name, *may_fail[name])
            graph.add_node(name, _in_thread(threads, step), **options)
        graph.add_edge(START, "evidence")
        graph.add_edge("evidence", "search")
        graph.add_edge("evidence", "liquidity")
        graph.add_edge("search", "propose")
        graph.add_edge("liquidity", "propose")
        graph.add_edge("propose", "guard")
        graph.add_edge("guard", END)
        self.graph = graph.compile()

    def run(self, tenant: str, case: dict[str, Any]) -> dict[str, Any]:
        state = asyncio.run(self.graph.ainvoke({"tenant": tenant, "case": case, "gaps": []}))
        return state["recommendation"]


def _in_thread(threads: ThreadPoolExecutor, step: Callable[[State], State]) -> Callable[[State], Any]:
    async def node(state: State) -> State:
        return await asyncio.get_running_loop().run_in_executor(threads, step, state)

    return node


def _gap(name: str, following: str, message: str) -> Callable[[State, NodeError], Command]:
    def handler(state: State, error: NodeError) -> Command:
        log.warning("The step %s failed: %r", name, error)
        return Command(update={"gaps": [message]}, goto=following)

    return handler
