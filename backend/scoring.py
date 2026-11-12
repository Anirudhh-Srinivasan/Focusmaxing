"""Legacy Kotlin XP policy plus an independent 50/30/20 DawgScore."""

from datetime import UTC, datetime, timedelta

RANKS = [
    (0, "Bronze"),
    (1000, "Silver"),
    (2500, "Gold"),
    (5000, "Platinum"),
    (9000, "Diamond"),
    (15000, "Master"),
    (25000, "Grandmaster"),
]


def rank_for_xp(xp):
    return next(label for threshold, label in reversed(RANKS) if max(0, xp) >= threshold)


def segment_score(words, seconds, recall, interruptions):
    capped = int(min(max(0, words), max(0, seconds) / 60 * 400))
    recall_factor = recall / 100 if recall >= 45 else 0.0
    focus_factor = max(0.5, 1 - 0.05 * max(0, interruptions))
    # Python round and Kotlin math.round both use ties-to-even.
    return {
        "cappedWords": capped,
        "recallFactor": recall_factor,
        "focusFactor": focus_factor,
        "points": round(capped * recall_factor * focus_factor / 50),
    }


def observe(session, now):
    """Advance only from server clocks; never count paused or beyond committed time."""
    if session["status"] == "running":
        elapsed = max(0, now - session["activeSinceMs"])
        session["activeMs"] = min(session["durationSeconds"] * 1000, session["activeMs"] + elapsed)
        session["activeSinceMs"] = max(now, session["activeSinceMs"])
    elif (
        session["status"] == "paused"
        and not session["pauseCounted"]
        and now - session["pausedAtMs"] >= 30_000
    ):
        session["interruptions"] += 1
        session["pauseCounted"] = True
    return session["activeMs"] // 1000


def dawg_breakdown(session):
    active = session["activeMs"] // 1000
    completion = min(100.0, active * 100 / session["durationSeconds"])
    recall = sum(s["recallScore"] * s["activeSeconds"] for s in session["segments"]) / max(1, active)
    consistency = max(0, 100 - 5 * session["interruptions"])
    return {
        "completionScore": round(completion, 2),
        "recallScore": round(recall, 2),
        "consistencyScore": consistency,
        "dawgScore": round(0.5 * completion + 0.3 * recall + 0.2 * consistency, 2),
    }


def award(profile, session, now, abandoned, fast=False):
    active = session["activeMs"] // 1000
    today = datetime.fromtimestamp(now / 1000, UTC).date()
    date_key = today.isoformat()
    qualifies = active >= (60 if fast else 600)
    already = max(0, profile.get("soloPointsToday", 0)) if profile.get("soloPointsDate") == date_key else 0
    raw = sum(s["points"] for s in session["segments"])
    points = min(raw, max(0, 600 - already)) if qualifies else 0
    xp = max(0, profile.get("xp", 0)) + points
    streak = max(0, profile.get("streak", 0))
    if qualifies:
        last = profile.get("lastCountedSessionDate")
        streak = (
            max(1, streak)
            if last == date_key
            else streak + 1
            if last == (today - timedelta(days=1)).isoformat()
            else 1
        )
        profile.update(
            sessionsPlayed=profile.get("sessionsPlayed", 0) + 1,
            lastCountedSessionDate=date_key,
            soloPointsDate=date_key,
            soloPointsToday=already + points,
            streak=streak,
        )
    profile.update(xp=xp, dawgRank=rank_for_xp(xp))
    segments = []
    remaining = points
    for source in session["segments"]:
        credited = min(remaining, source["points"])
        remaining -= credited
        segments.append({**source, "points": credited})
    return {
        "sessionId": session["sessionId"],
        "roomCode": session.get("roomCode"),
        "topic": session["topic"],
        "materialId": session["localMaterialId"],
        "materialName": session["materialName"],
        "startedAtMs": session["startedAtMs"],
        "endedAtMs": now,
        "durationSeconds": session["durationSeconds"],
        "activeSeconds": active,
        "startPage": session["startPage"],
        "lastPageReached": session["lastPageReached"],
        "segments": segments,
        "totalWordsCovered": sum(s["wordsCovered"] for s in segments),
        "interruptions": session["interruptions"],
        "rawPoints": raw,
        "totalPoints": points,
        "counted": qualifies,
        "abandoned": abandoned,
        "dateKey": date_key,
        "xpAfter": xp,
        "rankAfter": profile["dawgRank"],
        **dawg_breakdown(session),
    }


def pairwise_rp(scores):
    """Each unordered pair transfers round((A-B)/10) RP; signed totals are zero-sum."""
    deltas = dict.fromkeys(scores, 0)
    members = sorted(scores)
    for index, left in enumerate(members):
        for right in members[index + 1 :]:
            transfer = round((scores[left] - scores[right]) / 10)
            deltas[left] += transfer
            deltas[right] -= transfer
    return deltas
