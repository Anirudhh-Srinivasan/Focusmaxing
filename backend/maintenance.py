"""Owner-run/scheduled ranked deadline settlement. Dry-run unless --apply.

Use the same secret environment/identity as the backend. No deletion or retention
policy is invented here. Do not expose this entrypoint as an unauthenticated API.
"""

import argparse
import asyncio
import json

from google.cloud.firestore_v1.base_query import FieldFilter

from main import create_app
from persistence import FirestoreStore


def settle_candidates(service, candidates, *, apply=False):
    counts = {"scanned": 0, "eligible": 0, "settled": 0, "failed": 0}
    for code, room in candidates:
        counts["scanned"] += 1
        if (
            room.get("status") != "studying"
            or room.get("battleDeadlineAtMs", float("inf")) >= service.clock()
            or not room.get("battleMemberIds")
        ):
            continue
        counts["eligible"] += 1
        if apply:
            try:
                result = service.settle_room(code, room["battleMemberIds"][0])
                counts["settled"] += int(result["status"] == "finished")
            except Exception:
                # Avoid dumping raw SDK exceptions/project data into scheduler logs.
                counts["failed"] += 1
    return counts


async def run(args):
    app = create_app()
    async with app.router.lifespan_context(app):
        service = app.state.service
        if not isinstance(service.store, FirestoreStore):
            raise RuntimeError("Maintenance requires the real Firebase document store")
        query = (
            service.store.db.collection("rooms")
            .where(filter=FieldFilter("status", "==", "studying"))
            .where(filter=FieldFilter("battleDeadlineAtMs", "<", service.clock()))
            .order_by("battleDeadlineAtMs")
            .limit(args.limit)
        )
        candidates = [(snapshot.id, snapshot.to_dict()) for snapshot in query.stream(timeout=15)]
        counts = settle_candidates(service, candidates, apply=args.apply)
        print(json.dumps({"event": "deadline_settlement", "dryRun": not args.apply, **counts}))
        return int(counts["failed"] > 0)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apply", action="store_true", help="Commit authoritative deadline settlements")
    parser.add_argument("--limit", type=int, default=100, choices=range(1, 501), metavar="1..500")
    args = parser.parse_args()
    raise SystemExit(asyncio.run(run(args)))


if __name__ == "__main__":
    main()
