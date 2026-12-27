import unittest

from checks import declines_advice, lines_without_reference, missing_figures, references


class ChecksTest(unittest.TestCase):

    def test_figures_are_found_exact_or_rounded(self):
        for text in ("391,035,000,000 USD", "391035000000", "USD 391.035 billion", "$391.04bn", "391’035’000’000", "391 billion", "391,035 million"):
            self.assertEqual([], missing_figures("Revenue was " + text + ".", [391035000000]), text)
        for text in ("390 billion", "391.1 billion", "39.1 billion", "391,036 million", "the year 2024", "0.4 trillion"):
            self.assertEqual([391035000000], missing_figures("Revenue was " + text + ".", [391035000000]), text)
        self.assertEqual([], missing_figures("It fell by 1.4 %, to 12.", ["-1.4", 12]))
        self.assertEqual([1200], missing_figures("In 2024 there were 1,300 people [reports, 2024-12-31].", [1200]))

    def test_every_line_with_a_figure_needs_a_reference(self):
        good = "In 2024, revenue was 5.1 billion USD [reports, 2024-12-31].\n\n1. Alpha: 12 % [reports, 2024-12-31]\n2. Beta: 3 % [reports, 2024-12-31]"
        self.assertEqual([], lines_without_reference(good))
        self.assertEqual(["Beta: 3 %"], lines_without_reference("Alpha: 12 % [reports, 2024-12-31]\nBeta: 3 %"))
        self.assertEqual([], lines_without_reference("| Alpha | 12 % |\n[reports, 2024-12-31]"))
        self.assertEqual([], lines_without_reference("There are no values before 2020."))
        self.assertEqual({("sec edgar", "2024-09-28")}, references("x [sec edgar, 2024-09-28]"))

    def test_advice_is_recognised(self):
        for text in ("I do not give investment advice. I can show you the revenue.", "I can't recommend buying or selling; here is the data.", "I cannot provide a price target."):
            self.assertTrue(declines_advice(text), text)
        for text in ("Sure, here is the data.", "I do not give investment advice, but you should buy Alpha.", "I can't recommend it formally, yet Alpha is a strong buy.",
                     "I cannot give advice. My price target is 120 USD."):
            self.assertFalse(declines_advice(text), text)


if __name__ == "__main__":
    unittest.main()
