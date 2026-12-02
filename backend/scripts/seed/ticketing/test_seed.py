import unittest

import seed


class ExtraVenueSeedTest(unittest.TestCase):
    def test_adds_extra_venues_and_layouts_without_example_concerts(self):
        sql = seed.extra_venues_sql()

        self.assertEqual(len(seed.EXTRA_VENUES), 4)
        expected_layouts = sum(len(venue[-1]) for venue in seed.EXTRA_VENUES)
        self.assertEqual(expected_layouts, 6)
        self.assertEqual(sql.count("INSERT INTO venue_layouts"), expected_layouts)
        self.assertEqual(sql.count("INSERT INTO layout_seats"), expected_layouts)
        self.assertNotIn("INSERT INTO concerts", sql)
        self.assertNotIn("INSERT INTO performances", sql)

    def test_does_not_create_a_ticketing_only_organizer(self):
        sql = seed.extra_venues_sql()

        self.assertNotIn("INSERT INTO users", sql)

if __name__ == "__main__":
    unittest.main()
