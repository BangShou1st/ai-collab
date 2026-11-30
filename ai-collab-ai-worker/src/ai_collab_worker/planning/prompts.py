"""规划 PromptPack 取用与渲染。"""

from __future__ import annotations

from collections.abc import Mapping
from typing import Final

from ai_collab_worker.prompts.render import load_current, render_template
from ai_collab_worker.prompts.store import PromptStore

SKELETON_SYSTEM: Final[str] = "planning.skeleton.system"
SKELETON_USER: Final[str] = "planning.skeleton.user"
DETAIL_SYSTEM: Final[str] = "planning.detail.system"
DETAIL_USER: Final[str] = "planning.detail.user"
REFLECT_SYSTEM: Final[str] = "planning.reflect.system"
REFLECT_USER: Final[str] = "planning.reflect.user"
REPAIR_SYSTEM: Final[str] = "planning.repair.system"
REPAIR_USER: Final[str] = "planning.repair.user"
PARTIAL_SYSTEM: Final[str] = "planning.partial.system"
PARTIAL_USER: Final[str] = "planning.partial.user"


class PlanningPromptComposer:
    def __init__(self, store: PromptStore) -> None:
        self._store = store

    def pair(
        self, prefix: str, system: Mapping[str, str], user: Mapping[str, str]
    ) -> tuple[str, str]:
        system_text = render_template(load_current(self._store, f"{prefix}.system").text, system)
        user_text = render_template(load_current(self._store, f"{prefix}.user").text, user)
        return system_text, user_text


__all__ = [
    "DETAIL_SYSTEM",
    "DETAIL_USER",
    "PARTIAL_SYSTEM",
    "PARTIAL_USER",
    "REFLECT_SYSTEM",
    "REFLECT_USER",
    "REPAIR_SYSTEM",
    "REPAIR_USER",
    "SKELETON_SYSTEM",
    "SKELETON_USER",
    "PlanningPromptComposer",
]
