"""Synthetic geometry negatives only, no device."""
import unittest
from reader_modal_scope import compact_shape, close_lineage, only_close_clickable

class CompactModalTest(unittest.TestCase):
    def setUp(self):
        self.kw=dict(width=1080,height=1920,scope=(0,81,1080,1839),
            title=(81,162,619,288),close_label=(767,1624,958,1731),
            close_owner=(726,1597,999,1759),viewport=(81,342,999,1515),
            viewport_owned=True,empty_anchors=None,empty_owned=False,background=False)
    def gate(self,**changes):
        return compact_shape(**(self.kw|changes))
    def test_measured_full_width_candidate_passes_only_owned_geometry(self):
        self.assertTrue(self.gate())
        for scope in ((0,81,1000,1839),(20,81,1080,1839),(0,0,1080,1839),(0,81,1080,1920)):
            self.assertFalse(self.gate(scope=scope))
    def test_background_and_viewport_ownership_fail_closed(self):
        self.assertFalse(self.gate(background=True))
        self.assertFalse(self.gate(viewport_owned=False))
        self.assertFalse(self.gate(viewport=(0,342,999,1515)))
        self.assertFalse(self.gate(viewport=(81,270,999,1515)))
        self.assertFalse(self.gate(viewport=(81,342,999,1600)))
        self.assertFalse(self.gate(viewport=None,viewport_owned=False))
    def test_title_close_and_order_are_inward(self):
        self.assertFalse(self.gate(title=(0,162,619,288)))
        self.assertFalse(self.gate(close_label=(700,1624,958,1731)))
        self.assertFalse(self.gate(close_owner=(726,200,999,350)))
        self.assertFalse(self.gate(close_owner=(0,1597,999,1759)))
    def test_empty_requires_two_known_owned_inward_anchors(self):
        empty=((81,342,622,459),(81,486,999,700))
        self.assertTrue(self.gate(viewport=None,viewport_owned=False,empty_anchors=empty,empty_owned=True))
        self.assertTrue(self.gate(empty_anchors=empty,empty_owned=True))
        self.assertFalse(self.gate(viewport=None,viewport_owned=False,empty_anchors=empty,empty_owned=False))
        self.assertFalse(self.gate(empty_anchors=((0,342,622,459),empty[1]),empty_owned=True))
        self.assertFalse(self.gate(empty_anchors=(empty[1],empty[0]),empty_owned=True))
        self.assertFalse(self.gate(empty_anchors=((81,300,622,320),empty[1]),empty_owned=True))

    def test_nearest_clickable_and_extra_disabled_owners_fail_closed(self):
        self.assertTrue(close_lineage(((True,False,"false","true"),(True,True,"true","true"))))
        self.assertTrue(close_lineage(((True,True,"true","true"),)))
        self.assertFalse(close_lineage(((True,False,"true","false"),(True,True,"true","true"))))
        self.assertFalse(close_lineage(((True,True,"true","false"),)))
        self.assertFalse(close_lineage(((True,False,"unknown","true"),(True,True,"true","true"))))
        self.assertFalse(close_lineage(((False,False,"false","true"),(True,True,"true","true"))))
        self.assertFalse(close_lineage(((True,False,"true","true"),(True,True,"true","true"))))
        self.assertTrue(only_close_clickable(((True,False,"false","true"),(True,True,"true","true"))))
        self.assertFalse(only_close_clickable(((True,True,"true","true"),(True,False,"true","false"))))
        self.assertFalse(only_close_clickable(((True,True,"true","true"),(True,False,"true","true"))))
        self.assertFalse(only_close_clickable(((True,True,"true","true"),(True,False,"unknown","false"))))
        self.assertFalse(only_close_clickable(((True,True,"true","false"),(True,False,"false","true"))))

    def test_foreign_and_unknown_descendants_are_never_filtered(self):
        owner=(True,True,"true","true")
        for other in ((False,False,"false","true"),(False,False,"true","true"),
                      (False,False,"true","false"),(None,False,"false","true"),
                      (None,False,"true","false"),(False,False,None,None)):
            self.assertFalse(only_close_clickable((owner,other)))
        self.assertFalse(only_close_clickable(((False,True,"true","true"),)))
        self.assertTrue(only_close_clickable((owner,(True,False,"false","false"))))

if __name__=="__main__":
    unittest.main()
