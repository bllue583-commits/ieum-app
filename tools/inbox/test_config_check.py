import json
import os
import re
import unittest

import config_check as cc

HERE = os.path.dirname(os.path.abspath(__file__))


class ConfigCheckTest(unittest.TestCase):
    def test_the_file_in_the_repository_is_valid(self):
        with open(os.path.join(HERE, "..", "..", "ops", "inbox-config.json"), encoding="utf-8") as f:
            self.assertEqual(cc.problems(json.load(f)), [])

    def test_the_blocks_of_removed_parts_may_stay_or_go(self):
        old = {"bench": {"on": False}, "samples": {"on": False}, "review": {"on": False, "perDay": 6}}
        self.assertEqual(cc.problems(old), [])
        self.assertEqual(cc.dropped({}, old), [])
        self.assertTrue(cc.problems({"review": True}))

    def test_the_update_block(self):
        for v in (True, False):
            self.assertEqual(cc.problems({"update": {"enforce": v}}), [])
        for bad in ({"enforce": "true"}, {"enforce": 1}, {}, {"enforce": True, "x": 1}, True):
            self.assertTrue(cc.problems({"update": bad}), bad)
        self.assertEqual(len(cc.dropped({}, {"update": {"enforce": True}})), 1)

    def test_unknown_blocks_are_refused(self):
        self.assertTrue(cc.problems({"bnch": {"on": True}}))
        self.assertTrue(cc.problems([]))

    def test_an_empty_object_is_valid_and_off(self):
        self.assertEqual(cc.problems({}), [])
        self.assertEqual(cc.summary({}), "budgetMin=20 budgetPct=5 webMax=2000 site=default")

    def test_the_battery_budget(self):
        # v4.3 r24-3: a whole number 10..60; the phone takes anything else as 20, so the copy step refuses it.
        self.assertEqual(cc.problems({"power": {"budgetMin": 40}}), [])
        self.assertEqual(cc.summary({"power": {"budgetMin": 40}}), "budgetMin=40 budgetPct=5 webMax=2000 site=default")
        self.assertEqual(cc.problems({"power": {}}), [])
        for bad in (5, 100, "40", 40.5, True, None):
            self.assertTrue(cc.problems({"power": {"budgetMin": bad}}), bad)
        self.assertTrue(cc.problems({"power": {"budget": 40}}))
        self.assertTrue(cc.problems({"power": 40}))

    def test_the_battery_share(self):
        # v4.6 r27-1: a whole number 3..15; the phone takes anything else as 5, so the copy step refuses it.
        cfg = {"power": {"budgetMin": 40, "budgetPct": 10}}
        self.assertEqual(cc.problems(cfg), [])
        self.assertEqual(cc.summary(cfg), "budgetMin=40 budgetPct=10 webMax=2000 site=default")
        self.assertEqual(cc.problems({"power": {"budgetPct": 3}}), [])
        self.assertEqual(cc.problems({"power": {"budgetPct": 15}}), [])
        for bad in (2, 16, "10", 10.5, True, None):
            self.assertTrue(cc.problems({"power": {"budgetPct": bad}}), bad)
        # An old config with the minutes only stays valid (the share is the default).
        self.assertEqual(cc.problems({"power": {"budgetMin": 40}}), [])

    def test_the_night_minutes(self):
        # v5.0 r31-1 (DESIGN_V8 11-2, review M5): a whole number 0..180 (0 = off); the phone takes anything else as 150.
        for ok in (0, 1, 150, 180):
            self.assertEqual(cc.problems({"power": {"nightMin": ok}}), [], ok)
        self.assertEqual(cc.problems({"power": {"budgetMin": 40, "budgetPct": 10, "nightMin": 120}}), [])
        for bad in (-1, 181, "150", 150.5, True, None):
            self.assertTrue(cc.problems({"power": {"nightMin": bad}}), bad)
        self.assertTrue(cc.problems({"power": {"nightMinutes": 150}}))

    def test_the_web_view_cap(self):
        # v4.4 r25 review: a whole number 1000..6000; the phone takes anything else as 2000, so the copy step refuses it.
        self.assertEqual(cc.problems({"kakao": {"webMax": 3500}}), [])
        self.assertEqual(cc.summary({"kakao": {"webMax": 3500}}), "budgetMin=20 budgetPct=5 webMax=3500 site=default")
        for bad in (999, 6001, "3500", 3500.5, True, None):
            self.assertTrue(cc.problems({"kakao": {"webMax": bad}}), bad)
        self.assertTrue(cc.problems({"kakao": {"max": 3000}}))
        self.assertTrue(cc.problems({"kakao": 3000}))

    def test_the_client_draft_switch(self):
        for ok in ("on", "guide", "off"):
            self.assertEqual(cc.problems({"kakao": {"webMax": 5900, "client": ok}}), [], ok)
        for bad in ("OFF", False, 0, None, ["off"]):
            self.assertTrue(cc.problems({"kakao": {"client": bad}}), bad)


    def test_the_forecast_site(self):
        # v4.5 r26-1: latitude 33..39, longitude 124..132, a label of 12 Korean or Latin letters at most (optional); the
        # phone takes anything else as Incheon, so the copy step refuses it.
        good = {"site": {"lat": 37.39, "lon": 126.64, "label": "송도"}}
        self.assertEqual(cc.problems(good), [])
        self.assertEqual(cc.summary(good), "budgetMin=20 budgetPct=5 webMax=2000 site=37.39,126.64")
        self.assertEqual(cc.problems({"site": {"lat": 37, "lon": 127}}), [])
        # r26-3: a null label is no label (the phone says "현장").
        self.assertEqual(cc.problems({"site": {"lat": 37, "lon": 127, "label": None}}), [])
        for bad in ({"lat": 40.1, "lon": 126.6}, {"lat": 37.4, "lon": 133}, {"lat": "37.4", "lon": 126.6}, {"lat": True, "lon": 126.6},
                    {"lat": 37.4}, {"lat": 37.4, "lon": 126.6, "label": "아주아주긴현장이름이에요열셋"},
                    {"lat": 37.4, "lon": 126.6, "label": "현장#1"}, {"lat": 37.4, "lon": 126.6, "label": ""},
                    {"lat": 37.4, "lon": 126.6, "name": "인천"}):
            self.assertTrue(cc.problems({"site": bad}), bad)
        self.assertTrue(cc.problems({"site": "인천"}))

    def test_the_db_format(self):
        for ok in (1, 2):
            self.assertEqual(cc.problems({"db": {"format": ok}}), [], ok)
        for bad in (0, 3, "2", True, 2.0):
            self.assertTrue(cc.problems({"db": {"format": bad}}), bad)
        self.assertTrue(cc.problems({"db": {"fmt": 2}}))
        self.assertTrue(cc.problems({"db": 2}))

    def test_the_db_retirement_switches(self):
        # v5.6 (design v5.7 R5, 9-3): off by default; only the listed values.
        for ok in (0, 30, 45, 60, 90):
            self.assertEqual(cc.problems({"db": {"retireDays": ok}}), [], ok)
        for bad in (1, 29, 31, 120, -30, "30", True, 30.0, None):
            self.assertTrue(cc.problems({"db": {"retireDays": bad}}), bad)
        for ok in (3, 14):
            self.assertEqual(cc.problems({"db": {"requestKeepDays": ok}}), [], ok)
        for bad in (0, 2, 7, 15, "3", False, 3.0):
            self.assertTrue(cc.problems({"db": {"requestKeepDays": bad}}), bad)
        self.assertEqual(cc.problems({"db": {"format": 2, "retireDays": 30, "requestKeepDays": 3}}), [])

    def test_the_retirement_sets_match_the_phone(self):
        src = open(os.path.join(HERE, "..", "..", "android", "app", "src", "main", "java", "kr", "callbrief", "DbRetire.kt"), encoding="utf-8").read()
        days = re.search(r"val DAYS=setOf\(([0-9,]+)\)", src).group(1)
        keeps = re.search(r"val KEEPS=setOf\(([0-9,]+)\)", src).group(1)
        self.assertEqual(tuple(int(x) for x in days.split(",")), cc.RETIRE_DAYS)
        self.assertEqual(tuple(int(x) for x in keeps.split(",")), cc.REQUEST_KEEP_DAYS)

    def test_the_db_limit(self):
        for ok in (16, 24, 32):
            self.assertEqual(cc.problems({"db": {"limitMiB": ok}}), [], ok)
        for bad in (0, 8, 20, 48, "24", True, 24.0, None):
            self.assertTrue(cc.problems({"db": {"limitMiB": bad}}), bad)
        src = open(os.path.join(HERE, "..", "..", "android", "app", "src", "main", "java", "kr", "callbrief", "DbLimit.kt"), encoding="utf-8").read()
        self.assertEqual(tuple(int(x) for x in re.search(r"val SIZES=setOf\(([0-9,]+)\)", src).group(1).split(",")), cc.LIMIT_MIB)
        self.assertEqual(1, len(cc.dropped({"db": {"format": 1}}, {"db": {"format": 1, "limitMiB": 24}})))

    def test_the_closing_count(self):
        for ok in ("off", "count", "on"):
            self.assertEqual(cc.problems({"tasks": {"autoClose": ok}}), [], ok)
        for bad in ("hide", True, None, 1, ["off"], "OFF"):
            self.assertTrue(cc.problems({"tasks": {"autoClose": bad}}), bad)
        self.assertTrue(cc.problems({"tasks": {"close": 1}}));self.assertTrue(cc.problems({"tasks": "off"}))
        self.assertEqual(cc.problems({"tasks": {"autoClose": "on", "rules": ["r1", "r3"], "quietDays": 14, "pastDays": 7}}), [])
        self.assertEqual(cc.problems({"tasks": {"rules": []}}), [])
        self.assertEqual(cc.problems({"tasks": {"rules": ["r1", "r1b", "r2", "r3", "guard60", "now"]}}), [])
        for bad in ({"rules": "r1"}, {"rules": ["r4"]}, {"rules": ["r1", "r1"]}, {"rules": [["r1"]]}, {"rules": None}, {"quietDays": 15}, {"quietDays": "14"}, {"pastDays": 5}, {"pastDays": True}):
            self.assertEqual(1, len(cc.problems({"tasks": bad})), bad)
        self.assertEqual(2, len(cc.dropped({"tasks": {"autoClose": "on"}}, {"tasks": {"autoClose": "on", "rules": ["r1"], "pastDays": 3}})))
        for ok in ("off", "count"):
            self.assertEqual(cc.problems({"tasks": {"skipNow": ok}}), [], ok)
        for bad in ("on", "yes", True, None, 1):
            self.assertEqual(1, len(cc.problems({"tasks": {"skipNow": bad}})), bad)
        self.assertEqual(1, len(cc.dropped({"tasks": {"autoClose": "on"}}, {"tasks": {"autoClose": "on", "skipNow": "count"}})))
        main = os.path.join(HERE, "..", "..", "android", "app", "src", "main", "java", "kr", "callbrief", "pipeline")
        src = open(os.path.join(main, "AutoClose.kt"), encoding="utf-8").read()
        for name, want in (("QUIET", cc.QUIET_DAYS), ("PAST", cc.PAST_DAYS)):
            self.assertEqual(tuple(int(x) for x in re.search(r"val %s=listOf\(([0-9,]+)\)" % name, src).group(1).split(",")), want)
        self.assertEqual(tuple(re.findall(r'"(\w+)"', re.search(r"val RULE_NAMES=listOf\(([^)]+)\)", src).group(1))), cc.HIDE_RULES)
        self.assertEqual(1, len(cc.dropped({}, {"tasks": {"autoClose": "off"}})))
        self.assertEqual(1, len(cc.dropped({"tasks": {}}, {"tasks": {"autoClose": "off"}})))

    def test_the_line_before_an_agreed_time(self):
        for ok in ({"mode": "off"}, {"mode": "count"}, {"mode": "on", "leadMin": 30}, {"leadMin": 90}, {}):
            self.assertEqual(cc.problems({"remind": ok}), [], ok)
        for bad in ({"mode": "ON"}, {"mode": True}, {"mode": ["on"]}, {"leadMin": 45}, {"leadMin": "60"}, {"leadMin": True}, {"at": 1}):
            self.assertEqual(1, len(cc.problems({"remind": bad})), bad)
        self.assertTrue(cc.problems({"remind": "on"}))
        self.assertEqual(1, len(cc.dropped({}, {"remind": {"mode": "on"}})))
        self.assertEqual(1, len(cc.dropped({"remind": {"mode": "on"}}, {"remind": {"mode": "on", "leadMin": 30}})))
        src = open(os.path.join(HERE, "..", "..", "android", "app", "src", "main", "java", "kr", "callbrief", "pipeline", "Remind.kt"), encoding="utf-8").read()
        self.assertEqual(tuple(int(x) for x in re.search(r"val LEADS=listOf\(([0-9,]+)\)", src).group(1).split(",")), cc.LEAD_MIN)

    def test_the_morning_mode(self):
        for ok in ({"mode": "old"}, {"mode": "new"}):
            self.assertEqual([], cc.problems({"morning": ok}), ok)
        for bad in ({}, {"mode": "on"}, {"mode": True}, {"mode": "new", "hour": 7}, []):
            self.assertEqual(1, len(cc.problems({"morning": bad})), bad)
        self.assertEqual(1, len(cc.dropped({}, {"morning": {"mode": "new"}})))

    def test_sticky_blocks_cannot_be_dropped(self):
        # Roadmap N8: a push that loses the block fails the copy step.
        prev = {"update": {"enforce": True}, "db": {"format": 2}, "power": {"budgetMin": 40}}
        self.assertEqual(cc.dropped({"update": {"enforce": True}, "db": {"format": 1}}, prev), [])
        self.assertEqual(len(cc.dropped({"update": {"enforce": True}}, prev)), 1)
        self.assertEqual(len(cc.dropped({}, prev)), 2)
        self.assertEqual(cc.dropped({}, {"power": {"budgetMin": 40}}), [])  # other blocks may go
        self.assertEqual(cc.dropped({}, None), [])  # no previous file

    def test_the_retirement_switches_cannot_be_dropped(self):
        prev = {"db": {"format": 1, "retireDays": 30, "requestKeepDays": 3}}
        got = cc.dropped({"db": {"format": 1}}, prev)
        self.assertEqual(2, len(got));self.assertIn("db.retireDays", got[0]);self.assertIn("switch off with 0", got[0])
        self.assertEqual([], cc.dropped({"db": {"format": 1, "retireDays": 0, "requestKeepDays": 14}}, prev))
        self.assertEqual([], cc.dropped({"db": {"retireDays": 90, "requestKeepDays": 3}}, prev))  # the value may move either way
        self.assertEqual([], cc.dropped({"db": {"format": 2}}, {"db": {"format": 1}}))

    def test_previous_on_the_command_line(self):
        import tempfile
        with tempfile.TemporaryDirectory() as d:
            new, old = os.path.join(d, "new.json"), os.path.join(d, "old.json")
            with open(new, "w") as f:
                json.dump({"kakao": {"webMax": 3000}}, f)
            with open(old, "w") as f:
                json.dump({"tasks": {"autoClose": "count"}}, f)
            self.assertEqual(cc.main(["x", new, "--previous", old]), 1)
            self.assertEqual(cc.main(["x", new, "--previous", os.path.join(d, "none.json")]), 0)
            self.assertEqual(cc.main(["x", new]), 0)
            self.assertEqual(cc.main(["x", new, "--previous"]), 2)
            with open(old, "w") as f:
                f.write("{not json")
            self.assertEqual(cc.main(["x", new, "--previous", old]), 1)  # unreadable is not "nothing to keep"


if __name__ == "__main__":
    unittest.main()
