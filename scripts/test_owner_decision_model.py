import unittest
from owner_decision_model import SerialOwner, Token, Key, Observation


class OwnerContract(unittest.TestCase):
    def setUp(self):
        self.m = SerialOwner("synthetic-process-A", "synthetic-service-A")
        self.a = self.m.commit_step(1, None, 100, committed=True).value
        self.b = self.m.commit_step(2, None, 200, committed=True).value

    def real(self, key):
        d = self.m.enqueue_real(key, self.obs(key))
        self.assertTrue(d.accepted)
        return d.value

    @staticmethod
    def obs(key, *, now=1000, status="running"):
        if not isinstance(key, Key):
            return None
        return Observation(key.step_id, status, key.due_at, now)

    def deliver(self, token, start_id, owner=None, observation=None):
        owner = owner or self.m
        admission = owner.pending.get(token)
        if observation is None and admission is not None:
            observation = self.obs(admission.key)
        return owner.deliver(token, start_id, owner.lifecycle, observation)

    def ack(self, key):
        return self.m.ack_real(key, self.obs(key))

    def ack_notification(self, key, token):
        return self.m.ack_notification(key, token, self.obs(key))

    def enqueue(self, key):
        return self.m.enqueue_real(key, self.obs(key))

    def expect_owner(self, token):
        self.assertEqual(self.m.active.candidate.token, token)

    def test_active_a_pending_b_cancel_exact_a(self):
        a, b = self.real(self.a), self.real(self.b)
        self.assertTrue(self.deliver(a, 1).accepted)
        d = self.m.commit_step(1, self.a, None, committed=True)
        self.assertEqual(d.effects, (("RELEASE_EXACT", a), ("REQUEST_STOP_IF_LATEST", 1)))
        self.assertIn(b, self.m.pending)
        self.assertTrue(self.deliver(b, 2).accepted)
        self.expect_owner(b)

    def test_b_active_cancel_unrelated_a_and_late_a(self):
        a, b = self.real(self.a), self.real(self.b)
        self.assertTrue(self.deliver(b, 2).accepted)
        self.assertEqual(self.m.commit_step(1, self.a, None, committed=True).effects, ())
        self.assertFalse(self.deliver(a, 3).accepted)
        self.expect_owner(b)

    def test_out_of_order_real_delivery_without_mutation(self):
        a, b = self.real(self.a), self.real(self.b)
        self.assertTrue(self.deliver(b, 1).accepted)
        d = self.deliver(a, 2)
        self.assertFalse(d.accepted)
        self.assertEqual(d.effects, ())
        self.expect_owner(b)

    def test_exact_stale_notification_cannot_stop_b(self):
        a, b = self.real(self.a), self.real(self.b)
        self.deliver(a, 1)
        replaced = self.deliver(b, 2)
        self.assertEqual(replaced.effects, (("REPLACE_EXACT", a, b),))
        self.assertFalse(self.ack_notification(self.a, b).accepted)
        self.assertFalse(self.ack_notification(self.a, None).accepted)
        self.assertEqual(self.ack_notification(self.a, a).effects, ())
        self.expect_owner(b)
        self.assertEqual(self.ack_notification(self.b, b).effects,
                         (("RELEASE_EXACT", b), ("REQUEST_STOP_IF_LATEST", 2)))
        self.assertFalse(self.ack_notification(self.b, b).accepted)

    def test_same_step_changed_due_and_recreated_same_due_distinct(self):
        a = self.real(self.a)
        self.deliver(a, 1)
        new = self.m.commit_step(1, self.a, 101, committed=True)
        self.assertEqual(new.effects[0], ("RELEASE_EXACT", a))
        old_new = new.value
        reread = self.m.commit_step(1, old_new, 100, committed=True).value
        self.assertNotEqual(reread, self.a)
        token = self.real(reread)
        self.deliver(token, 2)
        self.assertFalse(self.ack_notification(self.a, a).accepted)
        self.assertFalse(self.m.commit_step(1, old_new, None, committed=True).accepted)
        self.expect_owner(token)

    def test_queued_a_canceled_before_delivery(self):
        a = self.real(self.a)
        self.assertTrue(self.m.commit_step(1, self.a, None, committed=True).accepted)
        self.assertFalse(self.deliver(a, 1).accepted)
        self.assertIsNone(self.m.active)
        self.assertFalse(self.enqueue(self.a).accepted)

    def test_preview_cannot_preempt_real_and_stale_preview_ack(self):
        preview = self.m.enqueue_preview().value
        self.deliver(preview, 1)
        b = self.real(self.b)
        self.assertFalse(self.m.enqueue_preview().accepted)
        self.assertEqual(self.deliver(b, 2).effects, (("REPLACE_EXACT", preview, b),))
        self.assertFalse(self.m.ack_preview(preview).accepted)
        self.expect_owner(b)

    def test_pending_preview_real_delivery_late_preview(self):
        preview = self.m.enqueue_preview().value
        b = self.real(self.b)
        self.assertFalse(self.deliver(preview, 1).accepted)
        self.assertIsNone(self.m.active)
        self.assertTrue(self.deliver(b, 2).accepted)
        self.expect_owner(b)

    def test_unknown_null_and_out_of_order_start_preserve_owner(self):
        b = self.real(self.b)
        self.deliver(b, 4)
        for token, start in [(None, 5), (Token("other-process", "other-service", 1), 6), (b, 7), (None, 3)]:
            self.assertFalse(self.deliver(token, start).accepted)
            self.expect_owner(b)
        self.assertEqual(self.ack(self.b).effects[1], ("REQUEST_STOP_IF_LATEST", 7))

    def test_failed_storage_and_failed_launch_neither_replace_nor_retry(self):
        b = self.real(self.b)
        self.deliver(b, 1)
        self.assertFalse(self.m.commit_step(2, self.b, None, committed=False).accepted)
        self.expect_owner(b)
        a = self.real(self.a)
        self.assertTrue(self.m.request_failed(a).accepted)
        self.assertFalse(self.enqueue(self.a).accepted)
        self.assertFalse(self.deliver(a, 2).accepted)
        self.expect_owner(b)

    def test_dataset_generation_replacement_and_failed_replace(self):
        a = self.real(self.a)
        b = self.real(self.b)
        self.deliver(a, 1)
        self.assertFalse(self.m.commit_replace(committed=False).accepted)
        self.expect_owner(a)
        self.assertIn(b, self.m.pending)
        self.assertEqual(self.m.commit_replace(committed=True).effects[0], ("RELEASE_EXACT", a))
        new = self.m.commit_step(1, None, 100, committed=True).value
        self.assertNotEqual(new, self.a)
        self.assertFalse(self.deliver(b, 2).accepted)
        self.assertFalse(self.ack_notification(self.a, a).accepted)
        self.assertTrue(self.deliver(self.real(new), 3).accepted)

    def test_process_loss_not_recovery_explicit_new_session_rejects_old_token(self):
        old_token = self.real(self.a)
        other = SerialOwner("synthetic-process-B", "synthetic-service-B")
        new_key = other.commit_step(1, None, 100, committed=True).value
        new = other.enqueue_real(new_key, self.obs(new_key)).value
        self.assertNotEqual(new, old_token)
        self.assertFalse(self.deliver(old_token, 1, owner=other).accepted)
        self.assertTrue(self.deliver(new, 2, owner=other).accepted)
        self.assertFalse(other.ack_notification(self.a, old_token, self.obs(self.a)).accepted)
        # This demonstrates separation under a caller-supplied unique session, not durable recovery.

    def test_preview_pending_exact_cancel_and_legacy_is_not_preview(self):
        p = self.m.enqueue_preview().value
        self.assertFalse(self.m.ack_preview(None).accepted)
        self.assertTrue(self.m.ack_preview(p).accepted)
        self.assertFalse(self.deliver(p, 1).accepted)
        another = self.m.enqueue_preview().value
        self.assertNotEqual(p, another)
        self.deliver(another, 2)
        self.assertFalse(self.m.ack_preview(p).accepted)
        self.assertTrue(self.m.ack_preview(another).accepted)

    def test_ack_pending_before_delivery_does_not_change_b(self):
        a, b = self.real(self.a), self.real(self.b)
        self.deliver(b, 1)
        self.assertEqual(self.ack(self.a).effects, ())
        self.assertFalse(self.deliver(a, 2).accepted)
        self.assertFalse(self.enqueue(self.a).accepted)
        self.expect_owner(b)

    def test_rejected_malformed_and_unknown_key_no_mutation(self):
        for step,due in [(0,100),(-1,100),(True,100),(3,0),(3,-1),(3,True),(3,1.2)]:
            self.assertFalse(self.m.commit_step(step,None,due,committed=True).accepted)
        self.assertFalse(self.enqueue(None).accepted)
        self.assertFalse(self.ack(Key("wrong",1,1,100,1)).accepted)
        self.assertEqual(self.m.current,{1:self.a,2:self.b})

    def test_not_yet_delivered_or_failed_notification_token_is_not_ack(self):
        a = self.real(self.a)
        self.assertFalse(self.ack_notification(self.a, a).accepted)
        self.assertTrue(self.m.request_failed(a).accepted)
        self.assertFalse(self.ack_notification(self.a, a).accepted)
        self.assertFalse(self.m.request_failed(None).accepted)
        self.assertNotIn(self.a, self.m.acked)
        self.assertTrue(self.ack(self.a).accepted)  # Distinct trusted app path.

    def test_synthetic_fresh_eligibility_at_enqueue_delivery_and_ack(self):
        for obs in (None, Observation(1, "pending", 100, 1000),
                    Observation(1, "running", 101, 1000),
                    Observation(2, "running", 100, 1000),
                    Observation(1, "running", 100, 99),
                    Observation(True, "running", 100, 1000),
                    Observation(1, "running", 100, True)):
            self.assertFalse(self.m.enqueue_real(self.a, obs).accepted)
        a = self.real(self.a)
        self.assertFalse(self.m.deliver(a, 1, self.m.lifecycle, self.obs(self.a, now=99)).accepted)
        self.assertIsNone(self.m.active)
        b = self.real(self.b)
        self.assertTrue(self.deliver(b, 2).accepted)
        self.assertFalse(self.m.ack_real(self.b, self.obs(self.b, status="done")).accepted)
        self.assertFalse(self.m.ack_notification(self.b, b, self.obs(self.b, now=199)).accepted)
        self.expect_owner(b)
        self.assertTrue(self.m.ack_notification(self.b, b, self.obs(self.b, now=200)).accepted)

    def test_start_id_is_local_to_explicit_lifecycle(self):
        b = self.real(self.b)
        self.assertTrue(self.deliver(b, 7).accepted)
        self.assertFalse(self.m.deliver(b, 99, "different-service", self.obs(self.b)).accepted)
        self.expect_owner(b)
        self.assertEqual(self.m.latest_start_id, 7)
        # A separate synthetic one-lifecycle model may use start ID 1. This is not a recovery protocol.
        other = SerialOwner(self.m.session, "different-service")
        key = other.commit_step(2, None, 200, committed=True).value
        token = other.enqueue_real(key, self.obs(key)).value
        self.assertNotEqual(token, b)
        self.assertTrue(self.deliver(token, 1, owner=other).accepted)

    def test_python_bool_alias_does_not_admit_key_or_token(self):
        # Python dataclass equality treats True == 1; reject typed aliases before dict lookup.
        alias = Key(self.a.session, self.a.generation, True, self.a.due_at, self.a.incarnation)
        self.assertEqual(alias, self.a)
        self.assertFalse(self.m.enqueue_real(alias, self.obs(self.a)).accepted)
        self.assertFalse(self.m.commit_step(1, alias, None, committed=True).accepted)
        a = self.real(self.a)
        fake = Token(a.session, a.lifecycle, True)
        self.assertEqual(fake, a)
        self.assertFalse(self.m.request_failed(fake).accepted)
        self.assertFalse(self.m.deliver(fake, 1, self.m.lifecycle, self.obs(self.a)).accepted)
        self.assertTrue(self.deliver(a, 2).accepted)
        self.assertFalse(self.m.ack_notification(self.a, fake, self.obs(self.a)).accepted)
        self.expect_owner(a)

    def test_replaced_real_does_not_auto_replay(self):
        a,b=self.real(self.a),self.real(self.b)
        self.deliver(a,1)
        self.deliver(b,2)
        self.ack(self.b)
        self.assertIsNone(self.m.active)
        self.assertNotIn(self.a,self.m.acked)
        self.assertFalse(self.enqueue(self.a).accepted)
        # A remains unacknowledged; current product app prompt queue is separate from service replay.


if __name__ == "__main__":
    unittest.main(verbosity=2)
