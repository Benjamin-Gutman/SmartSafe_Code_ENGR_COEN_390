"""Bind each camera callback to the account that completed that access."""


class ScanActorTracker:
    def __init__(self):
        self._user_id = None

    def unlocked(self, source):
        if isinstance(source, bool) or not isinstance(source, (int, str)):
            self.clear()
            return
        try:
            value = int(source)
        except (TypeError, ValueError):
            value = 0
        self._user_id = value if value > 0 else None

    def clear(self):
        self._user_id = None

    def finish_access(self, on_result):
        actor = self._user_id
        self.clear()

        def finished(inventory):
            on_result(inventory, user_id=actor)

        return finished
