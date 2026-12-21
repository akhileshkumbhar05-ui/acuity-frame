import unittest

from tools.replay_benchmark import benchmark

WIDTH = HEIGHT = 32
FPS = 8


def scene(textured_cell):
    row, column = divmod(textured_cell, 4)
    return bytes(
        255 if y // 8 == row and x // 8 == column and (x + y) % 2 == 0 else 0
        for y in range(HEIGHT)
        for x in range(WIDTH)
    )


class ReplayBenchmarkTest(unittest.TestCase):
    def test_same_budget_distinguishes_texture_from_top_left_scan(self):
        frame = scene(15)
        report = benchmark([frame, frame], WIDTH, HEIGHT, FPS, budget=1, trace=True)
        contrast = report["policies"]["contrast_and_change"]
        scan = report["policies"]["scan_order"]

        self.assertEqual(contrast["attempted"], scan["attempted"])
        self.assertEqual(contrast["attempted"], 1)
        self.assertEqual(contrast["inspections"][0]["region"], 15)
        self.assertEqual(scan["inspections"][0]["region"], 0)
        self.assertEqual(contrast["total_detail"], 1.0)
        self.assertEqual(contrast["first_detail_ms"], 125)
        self.assertEqual(scan["total_detail"], 0)
        self.assertIsNone(scan["first_detail_ms"])

    def test_revision_change_consumes_budget_without_detail_credit(self):
        before = scene(0)
        after = scene(15)
        report = benchmark([before, after, after], WIDTH, HEIGHT, FPS, budget=2, trace=True)
        for policy in report["policies"].values():
            self.assertEqual(policy["attempted"], 2)
            self.assertEqual(policy["stale"], 1)
            self.assertEqual(policy["accepted"], 1)
            self.assertEqual(policy["inspections"][0]["status"], "stale")
            self.assertIsNone(policy["inspections"][0]["detail"])

    def test_last_frame_inspection_is_unresolved_not_stale(self):
        report = benchmark([scene(15)], WIDTH, HEIGHT, FPS, budget=1, trace=True)
        for policy in report["policies"].values():
            self.assertEqual(policy["accepted"], 0)
            self.assertEqual(policy["stale"], 0)
            self.assertEqual(policy["unresolved"], 1)
            self.assertIsNone(policy["inspections"][0]["resolved_frame"])

    def test_accepted_inspection_waits_until_following_frame_to_select_again(self):
        frame = scene(0)
        report = benchmark([frame] * 4, WIDTH, HEIGHT, FPS, budget=2, trace=True)
        for policy in report["policies"].values():
            self.assertEqual([event["selected_frame"] for event in policy["inspections"]], [0, 2])
            self.assertNotEqual(policy["inspections"][0]["region"], policy["inspections"][1]["region"])
            self.assertEqual(policy["accepted"], 2)


if __name__ == "__main__":
    unittest.main()
