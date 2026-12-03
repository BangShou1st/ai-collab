from ai_collab_worker.tasks.planning import _exception_locations


def test_exception_locations_include_frames_without_exception_message() -> None:
    message = "provider response details must stay out of logs"

    def fail() -> None:
        raise RuntimeError(message)

    try:
        fail()
    except RuntimeError as exc:
        locations = _exception_locations(exc)

    assert "fail:" in locations
    assert message not in locations
    assert "/" not in locations
    assert "\\" not in locations
