import unittest

from evaluate import fuse, metrics, choose, eligible, bootstrap, preview_ks


class ExperimentTest(unittest.TestCase):
    def test_archived_and_dual_preview_scores(self):
        self.assertEqual(preview_ks({"rrfK": 60}), (60, 60))
        k = preview_ks({"bm25RrfK": 3, "vectorRrfK": 2})
        self.assertEqual(fuse(["bm"], ["vec", "second"], *k), ["vec", "bm", "second"])

    def test_single_route_missing_contributes_zero(self):
        self.assertEqual(fuse(["a", "b"], ["c", "b"], 60, 60), ["b", "a", "c"])
        self.assertEqual(fuse(["a", "b"], ["c", "b"], 3, 79), ["a", "b", "c"])
        self.assertEqual(fuse([], ["z"], 60, 60), ["z"])

    def test_stable_tie_and_top_five(self):
        self.assertEqual(fuse(["b", "a"], ["a", "b"], 2, 2), ["b", "a"])
        self.assertEqual(fuse(list("abcdef"), [], 1, 1), list("abcde"))

    def test_no_preview_only_hits(self):
        items = [{"chunkId": "b", "vectorRank": 2}, {"chunkId": "x", "vectorRank": None},
                 {"chunkId": "a", "vectorRank": 1}]
        self.assertEqual(eligible(items, "vectorRank"), ["a", "b"])

    def test_partial_and_empty(self):
        recall, rr, ndcg = metrics({"b", "c"}, ["x", "b", "y", "z", "a", "c"])
        self.assertEqual((recall, rr), (0.5, 0.5))
        self.assertAlmostEqual(ndcg, 0.3868528072)
        self.assertEqual(metrics({"b"}, []), (0, 0, 0))

    def test_selection(self):
        grid = {(1, 1): (0.5, 0.9), (60, 60): (0.5, 0.9), (1, 3): (0.6, 0.4),
                (1, 2): (0.6, 0.5), (3, 1): (0.6, 0.5)}
        self.assertEqual(choose(grid), (1, 2))
        self.assertEqual(choose(grid, shared=True), (60, 60))

    def test_sampling_unit_is_document(self):
        self.assertEqual(bootstrap({"a": [0, 1], "b": [0.5, 0.5]}), (0.5, 0.5))


if __name__ == "__main__":
    unittest.main()
