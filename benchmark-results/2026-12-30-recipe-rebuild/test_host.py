import importlib.util
import unittest
from pathlib import Path
spec = importlib.util.spec_from_file_location('runner', Path(__file__).resolve().parent / 'run.py')
r = importlib.util.module_from_spec(spec)
spec.loader.exec_module(r)
class CpuSampleTest(unittest.TestCase):
 def test_iowait_and_steal_are_not_idle(self):
  self.assertEqual(r.linux_idle_percent([100,0,0,900,0,0,0,0,0,0],[105,0,0,990,3,0,0,2,0,0]),90.0)
 def test_guest_is_not_double_counted(self):
  self.assertEqual(r.linux_idle_percent([100,0,0,900,0,0,0,0,30,0],[110,0,0,990,0,0,0,0,40,0]),90.0)
 def test_invalid_sample_refused(self):
  with self.assertRaises(ValueError): r.linux_idle_percent([0]*10,[0]*10)
if __name__ == '__main__': unittest.main()
