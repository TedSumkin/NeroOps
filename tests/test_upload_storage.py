"""Keep the existing async storage API while serving sync uploads in a worker."""

import asyncio
import hashlib
from io import BytesIO

import pytest
from fastapi import UploadFile
from neroops.services.storage import MAX_FILE_SIZE, InvalidUpload, safe_filename, save_upload
from starlette.datastructures import Headers


def file_with(size, mime="image/png"):
    return UploadFile(
        BytesIO(b"a" * size),
        filename="../photo Неро.png",
        headers=Headers({"content-type": mime}),
    )


def test_upload_accepts_exact_limit_and_closes_input(tmp_path):
    original = file_with(MAX_FILE_SIZE)
    name, stored, size, digest = asyncio.run(save_upload(original, tmp_path))
    assert name == "photo_.png"
    assert safe_filename("../...") == "attachment"
    assert size == MAX_FILE_SIZE
    assert (tmp_path / stored).stat().st_size == size
    assert digest == hashlib.sha256(b"a" * size).hexdigest()
    assert original.file.closed


@pytest.mark.parametrize(("size", "mime"), [(MAX_FILE_SIZE + 1, "image/png"), (1, "text/plain")])
def test_rejected_upload_closes_input_and_removes_partial_file(tmp_path, size, mime):
    original = file_with(size, mime)
    with pytest.raises(InvalidUpload):
        asyncio.run(save_upload(original, tmp_path))
    assert list(tmp_path.iterdir()) == []
    assert original.file.closed
