"""Revisions (#8 "PR6·PR7 계약" decision 9): a session's file that is a newer revision of a file of the same course is
found without a provider, by the same family, a similar file name stem and shared word shingles of the two extractions.
The finding is a comparison Artifact on the newer Blob, its input_hashes [newer, older], and an add_relation Suggestion
`blob:<newer>|supersedes|blob:<older>` (D28). Synthetic text files and PDFs only.
"""

import hashlib
import json
from datetime import datetime, timedelta

from lecture_harness import lecture_hub, new_id
from pdf_files import pdf_bytes

from campuslife_hub import artifacts, lectures, mutations, revisions, store
from campuslife_hub.jobs import JobState
from campuslife_hub.providers import Capability
from campuslife_hub.store import Entity, EntityRef

TOPICS = ["이진", "탐색", "트리", "노드", "삽입", "삭제", "회전", "균형", "높이", "순회", "전위", "중위", "후위", "자식", "부모", "루트"]


def lecture_text(seed: int, lines: int = 40) -> str:
    """Lines of words no two seeds share in order: synthetic slides."""
    return "\n".join(
        " ".join(f"{TOPICS[(seed * 7 + line * 3 + word) % len(TOPICS)]}{seed}-{line}-{word}" for word in range(8)) for line in range(lines)
    )


V1 = lecture_text(1)
V2 = "\n".join([*V1.splitlines()[:36], "과제 제출 기한이 한 주 늘었습니다", "질문은 게시판에 남깁니다"])
"""The same slides with the last four lines changed: a revision."""
OTHER = lecture_text(2)
"""Slides of another lecture."""
EARLY, LATE = "2026-03-02T00:20:00.000Z", "2026-03-02T00:50:00.000Z"


def document(blob, **more):
    return {"v": 1, "kind": "document", "blob": blob, **more}


async def files(hub, session, *named, course=None):
    """Each (bytes, name, created_at) as a text file about the session; their Blobs in that order."""
    made = []
    for data, name, at in named:
        capture = await hub.document(session, data, name=name, mime="text/plain" if name.endswith(".txt") else "application/pdf", created_at=at)
        made.append(capture["attachments"][0]["blob_sha256"])
    return made


def revision_suggestions(rows):
    return [row for row in rows if row["action"] == "add_relation"]


async def test_a_later_file_of_the_session_that_revises_an_earlier_one_is_proposed_as_superseding_it(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        older, newer = await files(hub, session, (V1.encode(), "week3-slides.txt", EARLY), (V2.encode(), "week3-slides-v2.txt", LATE))
        await hub.settle()
        [compared] = await hub.jobs(revisions.COMPARE)
        [made] = await hub.artifacts(revisions.COMPARISON)
        body = await hub.body(made)
        [proposed] = revision_suggestions(await hub.suggestions())
        compared_calls = list(hub.provider.calls)

    assert compared.state is JobState.SUCCEEDED and compared.subject_ref == f"blob:{newer}"
    assert (made["subject_ref"], made["input_hashes"]) == (f"blob:{newer}", [newer, older])
    [block] = body["blocks"]
    assert block["payload"]["revision"] is True and block["refs"] == [document(newer), document(older)]
    assert proposed["proposed"] == {"id": f"blob:{newer}|supersedes|blob:{older}", "from": f"blob:{newer}", "type": "supersedes", "to": f"blob:{older}"}
    assert (proposed["state"], proposed["source_artifact_id"]) == ("open", made["id"])
    assert proposed["evidence"] == [document(newer), document(older)]
    assert {call[0] for call in compared_calls} <= {Capability.GENERATE}


async def test_the_newer_file_is_the_later_capture_whichever_the_hub_read_first(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        newer, older = await files(hub, session, (V2.encode(), "week3-slides-v2.txt", LATE), (V1.encode(), "week3-slides.txt", EARLY))
        await hub.settle()
        [proposed] = revision_suggestions(await hub.suggestions())

    assert proposed["proposed"]["id"] == f"blob:{newer}|supersedes|blob:{older}"


async def test_a_revision_in_a_later_session_of_the_same_course_is_found(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        course = await hub.course()
        week3 = await hub.session(course)
        week4 = await hub.session(course, title="4주차", date="2026-03-09")
        [older] = await files(hub, week3, (V1.encode(), "week3-slides.txt", EARLY))
        await hub.settle()
        [newer] = await files(hub, week4, (V2.encode(), "week3-slides-v2.txt", LATE))
        await hub.settle()
        found = revision_suggestions(await hub.suggestions())

    assert [row["proposed"]["id"] for row in found] == [f"blob:{newer}|supersedes|blob:{older}"]


async def test_the_same_files_in_another_courses_session_are_not_a_revision(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        mine = await hub.session(await hub.course("자료구조"))
        theirs = await hub.session(await hub.course("알고리즘"), title="4주차", date="2026-03-09")
        await files(hub, mine, (V1.encode(), "week3-slides.txt", EARLY))
        await files(hub, theirs, (V2.encode(), "week3-slides-v2.txt", LATE))
        await hub.settle()

        assert await hub.jobs(revisions.COMPARE) == []
        assert revision_suggestions(await hub.suggestions()) == []


async def test_the_same_text_in_another_family_is_not_a_revision(tmp_path):
    """A PDF exported from the text file is another family (identify), so another kind of file, not its revision."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await files(hub, session, (V1.encode(), "week3-slides.txt", EARLY), (pdf_bytes([V2]), "week3-slides-v2.pdf", LATE))
        await hub.settle()

        assert await hub.jobs(revisions.COMPARE) == []
        assert revision_suggestions(await hub.suggestions()) == []


async def test_the_same_text_under_an_unlike_name_is_not_a_revision(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await files(hub, session, (V1.encode(), "week3-slides.txt", EARLY), (V2.encode(), "syllabus.txt", LATE))
        await hub.settle()

        assert await hub.jobs(revisions.COMPARE) == []
        assert revision_suggestions(await hub.suggestions()) == []


async def test_a_like_name_with_other_text_is_compared_and_not_a_revision(tmp_path):
    """week3 and week4 slides: the names pass, the shingles do not; the comparison is kept and proposes nothing."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await files(hub, session, (V1.encode(), "week3-slides.txt", EARLY), (OTHER.encode(), "week4-slides.txt", LATE))
        await hub.settle()
        [compared] = await hub.jobs(revisions.COMPARE)
        [made] = await hub.artifacts(revisions.COMPARISON)
        body = await hub.body(made)
        found = revision_suggestions(await hub.suggestions())

    assert compared.state is JobState.SUCCEEDED
    assert body["blocks"][0]["payload"]["revision"] is False
    assert found == []


async def test_a_file_with_no_extraction_is_not_compared(tmp_path):
    """Bytes no reader takes: identify reads them, and nothing extracts them."""
    data = b"\x00\x01binary week3"
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        capture = await hub.document(session, data, name="week3-slides.bin", mime="application/octet-stream", created_at=EARLY)
        await hub.document(session, data + b"!", name="week3-slides-v2.bin", mime="application/octet-stream", created_at=LATE)
        await hub.settle()

        assert capture["attachments"][0]["role"] == "file"
        assert await hub.jobs(revisions.COMPARE) == []


async def test_planning_again_makes_no_second_comparison_of_the_same_pair(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await files(hub, session, (V1.encode(), "week3-slides.txt", EARLY), (V2.encode(), "week3-slides-v2.txt", LATE))
        await hub.settle()
        await files(hub, session, (OTHER.encode(), "notes.txt", "2026-03-02T01:00:00.000Z"))
        await hub.settle()
        compared = await hub.jobs(revisions.COMPARE)
        made = await hub.artifacts(revisions.COMPARISON)
        found = revision_suggestions(await hub.suggestions())

    assert len(compared) == 1 and len(made) == 1 and len(found) == 1


async def test_three_versions_are_three_pairs_each_newer_over_older(tmp_path):
    v3 = "\n".join([*V2.splitlines()[:36], "과제 제출 기한이 두 주 늘었습니다", "질문은 게시판에 남깁니다"])
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        one, two, three = await files(hub, session, (V1.encode(), "week3-slides.txt", EARLY), (V2.encode(), "week3-slides-v2.txt", LATE),
                                      (v3.encode(), "week3-slides-v3.txt", "2026-03-02T01:00:00.000Z"))
        await hub.settle()
        found = sorted(row["proposed"]["id"] for row in revision_suggestions(await hub.suggestions()))

    assert found == sorted([f"blob:{two}|supersedes|blob:{one}", f"blob:{three}|supersedes|blob:{one}", f"blob:{three}|supersedes|blob:{two}"])


def a_file(name, created_at, *, sha="1", capture="c1", attachment="a1", extraction="e1"):
    return revisions.File({"id": attachment, "blob_sha256": sha * 64, "original_filename": name},
                          {"id": capture, "created_at": created_at}, "text", extraction)


def test_half_the_shingles_shared_is_a_revision_and_less_is_not():
    """At least SHINGLE_OVERLAP of all (the boundary included): 2 shared of 4 is a revision, 1 of 3 is not."""
    assert revisions.revises(frozenset({("x",), ("y",), ("w",)}), frozenset({("x",), ("y",), ("v",)}))
    assert not revisions.revises(frozenset({("x",), ("y",)}), frozenset({("x",), ("z",)}))


def test_two_empty_extractions_are_no_revision():
    assert not revisions.revises(frozenset(), frozenset())


def test_stems_alike_at_the_threshold_are_compared_and_less_alike_are_not():
    """difflib's ratio of abcxy and abczw is 2·3/10 = 0.6, STEM_SIMILARITY itself; of abxyw and abczq 0.4."""
    assert revisions.stem_similarity("abcxy.txt", "abczw.txt") == revisions.STEM_SIMILARITY
    alike = [a_file("abcxy.txt", EARLY), a_file("abczw.txt", LATE, sha="2", capture="c2", attachment="a2")]
    unlike = [a_file("abxyw.txt", EARLY), a_file("abczq.txt", LATE, sha="2", capture="c2", attachment="a2")]

    assert [(pair.newer.sha256, pair.older.sha256) for pair in revisions.candidates(alike, alike)] == [("2" * 64, "1" * 64)]
    assert revisions.candidates(unlike, unlike) == []


def test_the_text_read_for_shingles_leaves_out_what_a_file_holds_and_stops_at_the_cap(tmp_path):
    body = {"v": 1, "blocks": [
        {"id": "1", "block_type": "media_info", "text": "duration 3 minutes"},
        {"id": "2", "block_type": "archive_listing", "text": "slides/week3.pdf"},
        {"id": "3", "block_type": "paragraph", "text": "가" * (revisions.SHINGLE_TEXT_CHARS + 10)},
    ]}
    path = tmp_path / "body.json"
    path.write_text(json.dumps(body), encoding="utf-8")

    assert revisions._text(path) == "가" * revisions.SHINGLE_TEXT_CHARS


def test_two_files_shared_at_the_same_instant_have_no_known_direction():
    """Rule G (PR7a Fix 1): which of two files of one Capture is newer is not known; no id decides it."""
    v1 = a_file("week3-slides-v1.pdf", EARLY, attachment="ffff")
    v2 = a_file("week3-slides-v2.pdf", EARLY, sha="2", attachment="0000")

    [pair] = revisions.candidates([v1, v2], [v1, v2])

    assert pair.directed is False


async def test_files_shared_at_the_same_instant_are_compared_and_no_supersedes_is_proposed(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await files(hub, session, (V1.encode(), "week3-slides-v1.txt", EARLY), (V2.encode(), "week3-slides-v2.txt", EARLY))
        await hub.settle()
        [made] = await hub.artifacts(revisions.COMPARISON)
        body = await hub.body(made)
        found = revision_suggestions(await hub.suggestions())

    [block] = body["blocks"]
    assert block["payload"]["revision"] is True and block["payload"]["newer_known"] is False
    assert "not known" in block["text"]
    assert found == []


async def test_the_same_blob_shared_twice_is_not_compared_with_itself(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        one, two = await files(hub, session, (V1.encode(), "week3-slides.txt", EARLY), (V1.encode(), "week3-slides-v2.txt", LATE))
        await hub.settle()

        assert one == two
        assert await hub.jobs(revisions.COMPARE) == []
        assert revision_suggestions(await hub.suggestions()) == []


async def test_a_new_extraction_of_a_compared_file_plans_a_new_comparison(tmp_path):
    """Rule H: the job_key names the extractions compared, so reading a file again compares it again."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        older, newer = await files(hub, session, (V1.encode(), "week3-slides.txt", EARLY), (V2.encode(), "week3-slides-v2.txt", LATE))
        await hub.settle()
        assert [spec for spec in await hub.plan(session) if spec.job_type == revisions.COMPARE] == []
        extraction = await hub.core.db.read(lambda snap: artifacts.current(snap, f"blob:{older}", lectures.EXTRACTION))
        later = (datetime.fromisoformat(extraction["created_at"]) + timedelta(seconds=1)).isoformat(timespec="milliseconds").replace("+00:00", "Z")
        again = {**extraction, "id": new_id(), "created_at": later, "job_key": "e" * 64}
        await hub.core.db.write(lambda tx: store.write(tx, EntityRef(Entity.ARTIFACT, again["id"]), again))

        [spec] = [spec for spec in await hub.plan(session) if spec.job_type == revisions.COMPARE]

    assert spec.inputs == (newer, older) and again["id"] in json.dumps(spec.params)


async def read_again(hub, sha256, text):
    """A new current extraction of the Blob holding text, as a reader run again makes one."""
    extraction = await hub.core.db.read(lambda snap: artifacts.current(snap, f"blob:{sha256}", lectures.EXTRACTION))
    body = {"v": 1, "blocks": [{"id": "1", "block_type": "paragraph", "text": text}]}
    content = (await hub.core.blobs.put_bytes(json.dumps(body).encode())).sha256
    later = (datetime.fromisoformat(extraction["created_at"]) + timedelta(seconds=1)).isoformat(timespec="milliseconds").replace("+00:00", "Z")
    again = {**extraction, "id": new_id(), "created_at": later, "job_key": hashlib.sha256(new_id().encode()).hexdigest(), "content_blob": content}
    await hub.core.db.write(lambda tx: store.write(tx, EntityRef(Entity.ARTIFACT, again["id"]), again))
    return again


async def compare_again(hub, session):
    [spec] = [spec for spec in await hub.plan(session) if spec.job_type == revisions.COMPARE]
    job = await hub.core.db.write(lambda tx: hub.registry.enqueue(tx, spec))
    return spec, job


def test_a_file_shared_again_later_does_not_give_a_direction_its_first_share_did_not():
    """Rule N (PR7a Fix 2): A and B first shared in one Capture, B again a week later; each Blob counts from its first
    Capture, so the pair has no direction whichever order the files come in or which session plans (re-review rr7)."""
    t1, t2 = "2026-03-02T00:30:00.000Z", "2026-03-09T00:30:00.000Z"
    a = a_file("week3-slides.pdf", t1, sha="a", capture="c1", attachment="x1", extraction="xa")
    b1 = a_file("week3-slides-v2.pdf", t1, sha="b", capture="c1", attachment="x2", extraction="xb")
    b2 = a_file("week3-slides-v2.pdf", t2, sha="b", capture="c2", attachment="x3", extraction="xb")

    found = [revisions.candidates([a, b1, b2], [a]), revisions.candidates([a, b2, b1], [a]), revisions.candidates([a, b1, b2], [b2])]

    assert [[pair.directed for pair in each] for each in found] == [[False], [False], [False]]


def test_the_newer_of_two_blobs_is_the_one_first_shared_later_whatever_was_shared_again():
    t1, t2, t3 = "2026-03-02T00:30:00.000Z", "2026-03-09T00:30:00.000Z", "2026-03-16T00:30:00.000Z"
    a1 = a_file("week3-slides.pdf", t1, sha="a", capture="c1", attachment="x1")
    b = a_file("week3-slides-v2.pdf", t2, sha="b", capture="c2", attachment="x2")
    a3 = a_file("week3-slides.pdf", t3, sha="a", capture="c3", attachment="x3")

    [pair] = revisions.candidates([a1, b, a3], [a3])

    assert (pair.newer.sha256, pair.older.sha256, pair.directed) == ("b" * 64, "a" * 64, True)


async def test_a_comparison_reads_the_extractions_its_job_names_not_the_current_ones(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        older, _ = await files(hub, session, (V1.encode(), "week3-slides.txt", EARLY), (V2.encode(), "week3-slides-v2.txt", LATE))
        await hub.settle()
        await read_again(hub, older, OTHER)
        _, job = await compare_again(hub, session)
        await read_again(hub, older, V1)
        await hub.settle()
        [made] = [each for each in await hub.artifacts(revisions.COMPARISON) if each["job_key"] == job.job_key]
        body = await hub.body(made)

    assert body["blocks"][0]["payload"]["revision"] is False


async def test_a_comparison_again_that_finds_no_revision_withdraws_the_open_supersedes(tmp_path):
    """Rule O: the Hub sets the older comparison's open supersedes Suggestion superseded; it is no user decision."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        older, _ = await files(hub, session, (V1.encode(), "week3-slides.txt", EARLY), (V2.encode(), "week3-slides-v2.txt", LATE))
        await hub.settle()
        [first] = revision_suggestions(await hub.suggestions())
        await read_again(hub, older, OTHER)
        await compare_again(hub, session)
        await hub.settle()
        found = revision_suggestions(await hub.suggestions())

    assert first["state"] == "open"
    assert [(each["id"], each["state"]) for each in found] == [(first["id"], "superseded")]


async def test_a_comparison_again_leaves_a_supersedes_the_user_decided(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        older, _ = await files(hub, session, (V1.encode(), "week3-slides.txt", EARLY), (V2.encode(), "week3-slides-v2.txt", LATE))
        await hub.settle()
        [first] = revision_suggestions(await hub.suggestions())
        [result] = await mutations.apply(hub.core.db, [{"mutation_id": new_id(), "op": "suggestion.dismiss", "suggestion_id": first["id"]}],
                                         hub.core.hub_device)
        await read_again(hub, older, OTHER)
        await compare_again(hub, session)
        await hub.settle()
        found = revision_suggestions(await hub.suggestions())

    assert result["result"] == "applied"
    assert [(each["id"], each["state"]) for each in found] == [(first["id"], "dismissed")]
