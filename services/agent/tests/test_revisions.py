"""Revisions (#8 "PR6·PR7 계약" decision 9): a session's file that is a newer revision of a file of the same course is
found without a provider, by the same family, a similar file name stem and shared word shingles of the two extractions.
The finding is a comparison Artifact on the newer Blob, its input_hashes [newer, older], and an add_relation Suggestion
`blob:<newer>|supersedes|blob:<older>` (D28). Synthetic text files and PDFs only.
"""

from lecture_harness import lecture_hub, new_id
from pdf_files import pdf_bytes

from campuslife_hub import revisions
from campuslife_hub.jobs import JobState
from campuslife_hub.providers import Capability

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
