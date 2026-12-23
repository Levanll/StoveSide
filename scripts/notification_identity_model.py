"""Test-only notification identity decisions. Not an Android parser, service, or notification API."""
from dataclasses import dataclass
import re
from owner_decision_model import Key, Token, Observation, Decision

MAX_LONG = (1 << 63) - 1
TAGGED_ID = 2000
NOTICE_ACTION = "synthetic.stove.ACK_NOTIFICATION_ONLY_V1"
LEGACY_ACTION = "cn.levanll.stoveside.DISMISS_ALARM"
PREFIX = "stoveside://notification-only/v1/"
LABEL = re.compile(r"[a-z0-9][a-z0-9-]{0,63}", re.ASCII)
NUMBER = re.compile(r"[1-9][0-9]{0,18}", re.ASCII)
EXTRA_KEYS = ("session", "lifecycle", "generation", "step", "due", "incarnation", "sequence")


@dataclass(frozen=True)
class TagId:
    tag: str | None
    id: int


@dataclass(frozen=True)
class Notice:
    key: Key
    token: Token


def positive_long(value):
    return type(value) is int and 0 < value <= MAX_LONG


def tagged_step(step_id):
    if not positive_long(step_id):
        return None
    # Non-null tag isolates untagged foreground (any numeric ID) and preserves per-step replacement.
    return TagId("stoveside.due.step." + str(step_id), TAGGED_ID)


def legacy_numeric_id(step_id):
    """Old Kotlin signed Int conversion, for illustrating collision only."""
    if not positive_long(step_id):
        return None
    return ((2000 + step_id + (1 << 31)) % (1 << 32)) - (1 << 31)


def legacy_ambiguous_decision(_tag_id):
    # Intentionally no actual cancellation or ACK. Old ID/channel/title cannot prove ownership.
    return Decision(False, (("NO_CANCEL_LEGACY_AMBIGUOUS",),))


def _good_label(value):
    return type(value) is str and LABEL.fullmatch(value) is not None


def valid_notice(notice):
    if type(notice) is not Notice or type(notice.key) is not Key or type(notice.token) is not Token:
        return False
    k, t = notice.key, notice.token
    return (_good_label(k.session) and _good_label(t.session) and _good_label(t.lifecycle)
            and k.session == t.session and all(positive_long(v) for v in
            (k.generation, k.step_id, k.due_at, k.incarnation, t.sequence)))


def fields(notice):
    k, t = notice.key, notice.token
    return dict(zip(EXTRA_KEYS, (k.session, t.lifecycle, k.generation, k.step_id,
                                  k.due_at, k.incarnation, t.sequence)))


def synthetic_action(notice):
    """Create matching typed data/extras for a pure model input, never a PendingIntent."""
    if not valid_notice(notice):
        return None
    values = fields(notice)
    return NOTICE_ACTION, PREFIX + "/".join(str(values[k]) for k in EXTRA_KEYS), values


def parse_synthetic_action(action, data, extras):
    """Strict example boundary for synthetic strings/dicts; real Bundle/Uri parsing remains open."""
    if type(action) is not str or action != NOTICE_ACTION or type(data) is not str or not data.startswith(PREFIX):
        return None
    if type(extras) is not dict or set(extras) != set(EXTRA_KEYS) or any(type(k) is not str for k in extras):
        return None
    parts = data[len(PREFIX):].split("/")
    if len(parts) != len(EXTRA_KEYS) or not all(_good_label(x) for x in parts[:2]):
        return None
    nums = parts[2:]
    if any(NUMBER.fullmatch(x) is None for x in nums):
        return None
    numbers = tuple(int(x) for x in nums)
    if not all(positive_long(x) for x in numbers):
        return None
    session, lifecycle = parts[:2]
    generation, step, due, incarnation, sequence = numbers
    candidate = Notice(Key(session, generation, step, due, incarnation), Token(session, lifecycle, sequence))
    expected = fields(candidate)
    # Exact native types and values; bool aliases, strings of integers and extra fields fail closed.
    if any(type(extras[k]) is not type(expected[k]) or extras[k] != expected[k] for k in EXTRA_KEYS):
        return None
    return candidate


class SerializedNoticeReference:
    """One synthetic ordered publication/ack scope. No adapter calls or shared AlarmAck writes."""
    def __init__(self, session, lifecycle):
        if not _good_label(session) or not _good_label(lifecycle):
            raise ValueError("Explicit canonical synthetic labels required")
        self.session = session
        self.lifecycle = lifecycle
        self.published = {}  # positive step ID -> current logical publication
        self.latest_sequence = 0

    def _eligible(self, notice, current, observed):
        # Inputs explicitly supplied as if freshly admitted by a serialized source. No database read.
        if not valid_notice(notice) or type(current) is not Key or type(observed) is not Observation:
            return False
        k, t = notice.key, notice.token
        # Reject Python typed aliases before equality; a real platform parser is separate.
        if not valid_notice(Notice(current, t)) or current != k:
            return False
        return (t.session == self.session and t.lifecycle == self.lifecycle
                and type(observed.step_id) is int and observed.step_id == k.step_id
                and type(observed.status) is str and observed.status == "running"
                and type(observed.due_at) is int and observed.due_at == k.due_at
                and type(observed.now) is int and k.due_at <= observed.now <= MAX_LONG)

    def register_logical_publication(self, notice, current, observed):
        """Logical admission only after caller-asserted publication; not proof OS notify occurred."""
        if not self._eligible(notice, current, observed) or notice.token.sequence <= self.latest_sequence:
            return Decision(False)
        self.latest_sequence = notice.token.sequence
        self.published[notice.key.step_id] = notice
        # Per-step key, exact same tag on due change. No migration/cancel of old untagged items.
        return Decision(True, (), tagged_step(notice.key.step_id))

    def acknowledge_notification_only(self, action, data, extras, current, observed):
        notice = parse_synthetic_action(action, data, extras)
        if notice is None or not self._eligible(notice, current, observed):
            return Decision(False)
        if self.published.get(notice.key.step_id) != notice:
            return Decision(False)
        del self.published[notice.key.step_id]
        # Symbolic only! Adapter must order cancellation with replacement and recheck token.
        # No foreground owner mutation, global stop, or actual shared AlarmAck invocation.
        return Decision(True, (
            ("ACK_NOTIFICATION_ONLY", notice.key),
            ("CANCEL_TAGGED_IF_SAME_TOKEN", tagged_step(notice.key.step_id), notice.token),
        ))
