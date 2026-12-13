import pathlib
import unittest
import xml.etree.ElementTree as ET


class PhoneLauncherTest(unittest.TestCase):
    def test_launcher_opens_main_settings_and_checklist_is_internal(self):
        manifest = ET.parse(pathlib.Path(__file__).resolve().parents[1] / "mobile/src/main/AndroidManifest.xml")
        android = "{http://schemas.android.com/apk/res/android}"
        activities = manifest.findall("./application/activity")
        launchers = []
        for activity in activities:
            for intent_filter in activity.findall("intent-filter"):
                actions = {item.get(android + "name") for item in intent_filter.findall("action")}
                categories = {item.get(android + "name") for item in intent_filter.findall("category")}
                if "android.intent.action.MAIN" in actions and "android.intent.category.LAUNCHER" in categories:
                    launchers.append(activity.get(android + "name"))
        self.assertEqual(["com.shilapi.xcertplay.CarPlayHostActivity"], launchers)
        checklist = next(a for a in activities if a.get(android + "name") == "com.shilapi.xcertplay.FirstUseActivity")
        self.assertEqual("false", checklist.get(android + "exported"))


if __name__ == "__main__":
    unittest.main()
