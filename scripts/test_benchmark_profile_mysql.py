import unittest
from unittest.mock import Mock

from benchmark_profile_mysql import writes


class ProfileWriteCounterTest(unittest.TestCase):
    def test_counts_profile_writes_without_session_or_lock_statements(self):
        sql = Mock(return_value='\n'.join([
            'SELECT id FROM users WHERE username = ? FOR UPDATE\t10',
            'UPDATE `users` SET `display_name` = ? WHERE `id` = ?\t7',
            'UPDATE users SET display_name = ? WHERE id = ?\t3',
            'INSERT INTO `user_profiles` ( user_id , bio , preferred_genres ) VALUES (...)\t8',
            'UPDATE SPRING_SESSION SET LAST_ACCESS_TIME = ? WHERE PRIMARY_ID = ?\t10',
            'INSERT INTO SPRING_SESSION_ATTRIBUTES (...) VALUES (...)\t2',
        ]))
        self.assertEqual(writes(sql), [10, 8])

    def test_initial_snapshot_may_have_no_digests(self):
        self.assertEqual(writes(Mock(return_value='')), [0, 0])
