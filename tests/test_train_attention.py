import unittest

from tools.replay_benchmark import Region
from tools.train_attention import Frame, policy_from, proposals, replay_clip, train


class AttentionTrainingTest(unittest.TestCase):
    def test_policy_matches_android_state_and_can_wait(self):
        detail = Region(0, 0, (0, 0, 1, 1), 0.3, 0.2)
        change = Region(1, 1, (1, 0, 2, 1), 0.5, 0.05)
        candidates = [detail, change]
        self.assertEqual(proposals(candidates)[0], "101")
        self.assertEqual(policy_from({"101": "texture"})(candidates), detail)
        self.assertIsNone(policy_from({"101": "wait"})(candidates))
        self.assertEqual(policy_from({})(candidates), change)

    def test_training_learns_to_save_one_look_for_later_detail(self):
        bounds = (0, 0, 4, 4)
        quiet = Frame([Region(0, 0, bounds, 0.1, 0.0)], {bounds: 0.0})
        texture = Frame([Region(0, 1, bounds, 0.7, 0.3)], {bounds: 0.8})
        clip = [quiet, quiet, texture, texture]
        table = train([clip], episodes=200, budget=1, seed=7)

        self.assertEqual(table["000"], "wait")
        report = replay_clip(clip, policy_from(table), 1).report(8, True)
        self.assertEqual(report["attempted"], 1)
        self.assertEqual(report["accepted"], 1)
        self.assertEqual(report["total_detail"], 0.8)
        self.assertEqual(report["inspections"][0]["selected_frame"], 2)


if __name__ == "__main__":
    unittest.main()
