"""Test-only pure decision oracle: serial input events, symbolic outputs, no Android or DB."""
from dataclasses import dataclass
from typing import Optional


@dataclass(frozen=True)
class Key:
    session: str
    generation: int
    step_id: int
    due_at: int
    incarnation: int


@dataclass(frozen=True)
class Token:
    session: str
    lifecycle: str
    sequence: int


@dataclass(frozen=True)
class Observation:
    # Synthetic caller-supplied fresh persisted evidence; not an external event parser or DB read.
    step_id: int
    status: str
    due_at: int
    now: int


@dataclass(frozen=True)
class Candidate:
    token: Token
    key: Optional[Key]  # None only for an explicitly admitted preview, never parsed defaults.


@dataclass(frozen=True)
class Owner:
    candidate: Candidate
    start_id: int


@dataclass(frozen=True)
class Decision:
    accepted: bool
    effects: tuple = ()
    value: object = None


class SerialOwner:
    """Only called sequentially. External serialization and trustworthy commit admission are assumptions."""
    def __init__(self, session, lifecycle):
        if type(session) is not str or not session or type(lifecycle) is not str or not lifecycle:
            raise ValueError("explicit synthetic session and one service lifecycle required")
        self.session = session
        self.lifecycle = lifecycle
        self.generation = 1
        self.incarnation = 0
        self.sequence = 0
        self.current = {}
        self.issued = {}  # exact real key -> unique attempted token; no implicit retry/replay
        self.delivered = {}  # exact logical activation token, not proof of Android notification publication
        self.pending = {}  # token -> admitted candidate
        self.acked = set()
        self.active = None
        self.latest_start_id = 0
        self.latest_real_sequence = 0

    def _token(self):
        self.sequence += 1
        return Token(self.session, self.lifecycle, self.sequence)

    @staticmethod
    def _positive_long(value):
        return type(value) is int and 0 < value <= (1 << 63) - 1

    def _valid_key(self, key):
        return (type(key) is Key and type(key.session) is str and key.session == self.session
                and all(self._positive_long(v) for v in
                        (key.generation, key.step_id, key.due_at, key.incarnation)))

    def _valid_token(self, token):
        return (type(token) is Token and type(token.session) is str and token.session == self.session
                and type(token.lifecycle) is str and token.lifecycle == self.lifecycle
                and self._positive_long(token.sequence))

    def _matches_current(self, key):
        return self._valid_key(key) and self.current.get(key.step_id) == key

    def _eligible(self, key, observation):
        # These are typed oracle inputs only. Real Android deserialization and database/clock
        # admission need independently reviewed checks and serialization.
        return (self._matches_current(key) and isinstance(observation, Observation)
                and type(observation.step_id) is int and observation.step_id == key.step_id
                and type(observation.status) is str and observation.status == "running"
                and type(observation.due_at) is int and observation.due_at == key.due_at
                and type(observation.now) is int and key.due_at <= observation.now <= (1 << 63) - 1)

    def _drop_key(self, key):
        # Drop only exact pending/issued/ack key. Stale later delivery lacks admission.
        for token, c in list(self.pending.items()):
            if c.key == key:
                del self.pending[token]
        self.issued.pop(key, None)
        self.delivered.pop(key, None)
        self.acked.discard(key)
        if self.active and self.active.candidate.key == key:
            return self._release_active()
        return ()

    def _release_active(self):
        old = self.active
        assert old is not None
        self.active = None
        # These are symbolic owner-specific cleanup and conditional latest-start request.
        # No claim that Android accepted stopSelfResult or that audio actually stopped.
        return (("RELEASE_EXACT", old.candidate.token),
                ("REQUEST_STOP_IF_LATEST", self.latest_start_id))

    def commit_step(self, step_id, expected, new_due, *, committed):
        """Admit a serialized, authoritative committed mutation; not itself a DB transaction.
        None due removes current timed occurrence (pause/delete/complete).
        Equal due can still be a new incarnation, but only after an explicit committed transition.
        """
        if (committed is not True or not self._positive_long(step_id)
                or (expected is not None and not self._valid_key(expected))
                or self.current.get(step_id) != expected
                or (new_due is not None and not self._positive_long(new_due))):
            return Decision(False)
        effects = self._drop_key(expected) if expected else ()
        self.current.pop(step_id, None)
        if new_due is None:
            return Decision(True, effects)
        self.incarnation += 1
        key = Key(self.session, self.generation, step_id, new_due, self.incarnation)
        self.current[step_id] = key
        return Decision(True, effects, key)

    def commit_replace(self, *, committed):
        """Generation changes only on successful authoritative replace/restore commit."""
        if committed is not True:
            return Decision(False)
        effects = self._release_active() if self.active else ()
        self.generation += 1
        self.current.clear()
        self.pending.clear()
        self.issued.clear()
        self.delivered.clear()
        self.acked.clear()
        return Decision(True, effects)

    def enqueue_real(self, key, observation):
        if not self._eligible(key, observation) or key in self.acked or key in self.issued:
            return Decision(False)
        token = self._token()
        self.issued[key] = token
        self.pending[token] = Candidate(token, key)
        return Decision(True, (), token)

    def enqueue_preview(self):
        # Do not enqueue preview with a real owner OR real pending delivery.
        if ((self.active and self.active.candidate.key is not None)
                or any(c.key is not None for c in self.pending.values())):
            return Decision(False)
        # At most one preview attempt pending/active. A future request after dismissal gets new token.
        if self.active or self.pending:
            return Decision(False)
        token = self._token()
        self.pending[token] = Candidate(token, None)
        return Decision(True, (), token)

    def request_failed(self, token):
        """Failed launch request is a failed admission, never activation; no automatic retry."""
        if not self._valid_token(token) or token not in self.pending:
            return Decision(False)
        del self.pending[token]
        # Keep real attempted token to avoid implicitly inventing new retry behavior.
        return Decision(True)

    def deliver(self, token, start_id, lifecycle, observation=None):
        # Model integers monotonic only inside this explicitly labeled service lifecycle.
        # A new service instance needs a separate reviewed reconciliation policy.
        if (type(lifecycle) is not str or lifecycle != self.lifecycle or type(start_id) is not int
                or not self.latest_start_id < start_id <= (1 << 31) - 1):
            return Decision(False)
        self.latest_start_id = start_id
        c = self.pending.pop(token, None) if self._valid_token(token) else None
        if c is None:
            # Unknown/null/stale cannot stop current B or start as a preview.
            return self._reject_delivery(start_id)
        if c.key is None:
            if ((self.active and self.active.candidate.key is not None)
                    or any(p.key is not None for p in self.pending.values())):
                return self._reject_delivery(start_id)
        else:
            if (not self._eligible(c.key, observation) or c.key in self.acked
                    or c.token.sequence <= self.latest_real_sequence):
                return self._reject_delivery(start_id)
            self.latest_real_sequence = c.token.sequence
            self.delivered[c.key] = c.token
            # Later real wins over preview; delayed preview will fail admission.
            self.pending = {t: p for t, p in self.pending.items() if p.key is not None}

        old = self.active
        self.active = Owner(c, start_id)
        # One logical owner; atomic replacement decision, not a prescription to stop audio then start.
        eff = (("ACTIVATE", c.token),) if old is None else (
            ("REPLACE_EXACT", old.candidate.token, c.token),)
        return Decision(True, eff)

    def _reject_delivery(self, start_id):
        # Keep active owner's effects intact. No owner means adapter must satisfy reviewed FGS lifecycle.
        return Decision(False, () if self.active else (("REJECT_NO_OWNER_LIFECYCLE_UNRESOLVED", start_id),))

    def ack_real(self, key, observation, notification_token=None):
        # App prompt may supply key only; notification supplies exact emitted token as well.
        # Legacy/unknown/ambiguous broadcast must never be routed to this app-prompt pathway.
        if not self._eligible(key, observation):
            return Decision(False)
        if notification_token is not None and (not self._valid_token(notification_token)
                                               or self.delivered.get(key) != notification_token):
            return Decision(False)
        if key in self.acked:
            return Decision(False)
        self.acked.add(key)
        for token, c in list(self.pending.items()):
            if c.key == key:
                del self.pending[token]
        if self.active and self.active.candidate.key == key:
            return Decision(True, self._release_active())
        return Decision(True)

    def ack_notification(self, key, token, observation):
        # Never default missing notification data to app-prompt acknowledgment or preview.
        if not self._valid_token(token) or not self._valid_key(key):
            return Decision(False)
        return self.ack_real(key, observation, token)

    def ack_preview(self, token):
        if not self._valid_token(token):
            return Decision(False)
        c = self.pending.get(token)
        if c is not None and c.key is None:
            del self.pending[token]
            return Decision(True)
        if self.active and self.active.candidate.key is None and self.active.candidate.token == token:
            return Decision(True, self._release_active())
        return Decision(False)
