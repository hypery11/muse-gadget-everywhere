"""configure() points the SDK at the app; CI runs the SDK's own tests in the same process, so put it back."""
import pytest

from musegadget import config


@pytest.fixture(autouse=True)
def sdk_default_directory(monkeypatch):
    monkeypatch.setattr(config, "DEFAULT_STATE_DIR", config.DEFAULT_STATE_DIR)
