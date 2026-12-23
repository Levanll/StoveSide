import unittest
from dataclasses import replace
from owner_decision_model import Key, Token, Observation, SerialOwner
from notification_identity_model import (
    MAX_LONG, TAGGED_ID, NOTICE_ACTION, LEGACY_ACTION, PREFIX, TagId, Notice,
    tagged_step, legacy_numeric_id, legacy_ambiguous_decision, synthetic_action,
    parse_synthetic_action, SerializedNoticeReference,
)


class NotificationIdentityReferenceTests(unittest.TestCase):
    def setUp(self):
        self.a = Key("process-a", 1, 7100, 100, 1)
        self.b = Key("process-a", 1, 7100 + (1 << 32), 200, 2)
        self.na = Notice(self.a, Token("process-a", "service-a", 1))
        self.nb = Notice(self.b, Token("process-a", "service-a", 2))
        self.model = SerializedNoticeReference("process-a", "service-a")

    @staticmethod
    def obs(k, *, status="running", now=1000):
        return Observation(k.step_id, status, k.due_at, now)

    def publish(self, notice, current=None, observed=None):
        current = notice.key if current is None else current
        return self.model.register_logical_publication(notice, current, observed if observed is not None else self.obs(current))

    def ack(self, notice, current=None, observed=None):
        action, data, extras = synthetic_action(notice)
        current = notice.key if current is None else current
        return self.model.acknowledge_notification_only(action, data, extras, current,
            observed if observed is not None else self.obs(current))

    def test_collision_examples_and_tag_isolation(self):
        self.assertEqual(legacy_numeric_id(7100), 9100)
        self.assertEqual(legacy_numeric_id(self.a.step_id), legacy_numeric_id(self.b.step_id))
        self.assertNotEqual(tagged_step(self.a.step_id), tagged_step(self.b.step_id))
        self.assertNotEqual(tagged_step(self.a.step_id), TagId(None, TAGGED_ID))
        self.assertNotEqual(tagged_step(self.a.step_id), TagId(None, 9100))
        for value in (-1, 0, True, 1.0, "1", MAX_LONG + 1):
            self.assertIsNone(tagged_step(value))
        self.assertIsNotNone(tagged_step(MAX_LONG))

    def test_same_step_due_replacement_and_stale_token_never_cancel_new(self):
        self.assertTrue(self.publish(self.na).accepted)
        new = Notice(replace(self.a, due_at=101, incarnation=3), replace(self.na.token, sequence=2))
        self.assertEqual(self.publish(new).value, tagged_step(self.a.step_id))
        self.assertFalse(self.ack(self.na, current=new.key).accepted)
        self.assertFalse(self.ack(self.na).accepted)
        self.assertEqual(self.model.published[self.a.step_id], new)
        d = self.ack(new)
        self.assertEqual(d.effects, (("ACK_NOTIFICATION_ONLY", new.key),
            ("CANCEL_TAGGED_IF_SAME_TOKEN", tagged_step(self.a.step_id), new.token)))
        self.assertFalse(self.ack(new).accepted)

    def test_exact_round_trip_canonical_typed_data(self):
        action, data, extras = synthetic_action(self.na)
        self.assertEqual(action, NOTICE_ACTION)
        self.assertEqual(parse_synthetic_action(action, data, extras), self.na)

    def test_legacy_ambiguous_no_cancel_or_ack(self):
        a, data, extras = synthetic_action(self.na)
        self.assertTrue(self.publish(self.na).accepted)
        self.assertIsNone(parse_synthetic_action(LEGACY_ACTION, data, extras))
        self.assertFalse(self.model.acknowledge_notification_only(LEGACY_ACTION, data, extras,
                                                               self.a, self.obs(self.a)).accepted)
        d = legacy_ambiguous_decision(TagId(None, legacy_numeric_id(self.a.step_id)))
        self.assertEqual(d.effects, (("NO_CANCEL_LEGACY_AMBIGUOUS",),))
        self.assertEqual(self.model.published[self.a.step_id], self.na)

    def test_reject_data_variants(self):
        action, data, extras = synthetic_action(self.na)
        parts = data[len(PREFIX):].split("/")
        for replacement in ("07100", "-1", "0", "７１００", "%37%31", str(MAX_LONG + 1), "1e3"):
            bad = list(parts); bad[3] = replacement
            self.assertIsNone(parse_synthetic_action(action, PREFIX + "/".join(bad), extras))
        for bad in (data + "/", data + "?step=7100", data + "#fragment",
                    data.replace("process-a", "PROCESS-A"), data.replace("stoveside://", "http://")):
            self.assertIsNone(parse_synthetic_action(action, bad, extras))
        self.assertIsNone(parse_synthetic_action(None, data, extras))
        self.assertIsNone(parse_synthetic_action("other.action", data, extras))

    def test_reject_extras_missing_extra_bool_type_and_mismatch(self):
        action, data, extras = synthetic_action(self.na)
        wrong = dict(extras); del wrong["due"]
        for bad in (None, wrong, {**extras, "extra": 1}, {**extras, "generation": True},
                    {**extras, "step": "7100"}, {**extras, "due": 101}, {**extras, "session": "other"}):
            self.assertIsNone(parse_synthetic_action(action, data, bad))

    def test_fresh_status_due_clock_admission_and_ack(self):
        for obs in (Observation(self.a.step_id, "pending", self.a.due_at, 1000),
                    Observation(self.a.step_id, "running", 101, 1000),
                    Observation(self.a.step_id, "running", self.a.due_at, 99),
                    Observation(True, "running", self.a.due_at, 1000)):
            self.assertFalse(self.publish(self.na, observed=obs).accepted)
        self.assertTrue(self.publish(self.na).accepted)
        self.assertFalse(self.ack(self.na, observed=self.obs(self.a, status="done")).accepted)
        self.assertFalse(self.ack(self.na, observed=self.obs(self.a, now=99)).accepted)
        self.assertTrue(self.ack(self.na, observed=self.obs(self.a, now=100)).accepted)

    def test_dataset_and_same_due_incarnation_mismatch(self):
        self.assertTrue(self.publish(self.na).accepted)
        for current in (replace(self.a, generation=2), replace(self.a, incarnation=2),
                        replace(self.a, session="process-b"), replace(self.a, generation=True)):
            self.assertFalse(self.ack(self.na, current=current).accepted)
        self.assertEqual(self.model.published[self.a.step_id], self.na)

    def test_unknown_lifecycle_token_and_unpublished_notice(self):
        self.assertFalse(self.ack(self.na).accepted)
        unknown = Notice(self.a, replace(self.na.token, lifecycle="other-service"))
        self.assertFalse(self.publish(unknown).accepted)
        self.assertTrue(self.publish(self.na).accepted)
        self.assertFalse(self.ack(unknown).accepted)

    def test_out_of_order_logical_publication_rejected(self):
        self.assertTrue(self.publish(self.nb).accepted)
        self.assertFalse(self.publish(self.na).accepted)
        self.assertEqual(self.model.published, {self.b.step_id: self.nb})

    def test_notification_only_ack_does_not_mutate_foreground_owner(self):
        foreground = SerialOwner("process-a", "service-a")
        ka = foreground.commit_step(7100, None, 100, committed=True).value
        kb = foreground.commit_step(8000, None, 200, committed=True).value
        tb = foreground.enqueue_real(kb, self.obs(kb)).value
        self.assertTrue(foreground.deliver(tb, 1, foreground.lifecycle, self.obs(kb)).accepted)
        before = foreground.active
        notice = Notice(ka, Token("process-a", "service-a", 99))
        self.assertTrue(self.publish(notice).accepted)
        result = self.ack(notice)
        self.assertEqual(result.effects[0], ("ACK_NOTIFICATION_ONLY", ka))
        self.assertTrue(all("STOP" not in effect[0] and "RELEASE" not in effect[0] for effect in result.effects))
        self.assertEqual(foreground.active, before)
        self.assertNotIn(ka, foreground.acked)  # No actual shared ACK mutation by this isolated reference.

    def test_same_occurrence_higher_sequence_can_register_after_ack(self):
        # Intentional limitation: this reference does not share an ACK/replay ledger with owner.
        self.assertTrue(self.publish(self.na).accepted)
        self.assertTrue(self.ack(self.na).accepted)
        later = Notice(self.a, replace(self.na.token, sequence=2))
        self.assertTrue(self.publish(later).accepted)
        self.assertFalse(self.ack(self.na).accepted)
        self.assertTrue(self.ack(later).accepted)

    def test_two_current_tagged_notices_ack_exact_one(self):
        self.assertTrue(self.publish(self.na).accepted)
        self.assertTrue(self.publish(self.nb).accepted)
        result = self.ack(self.na)
        self.assertEqual(result.effects[1][1], tagged_step(self.a.step_id))
        self.assertEqual(self.model.published, {self.b.step_id: self.nb})


if __name__ == "__main__":
    unittest.main(verbosity=2)
