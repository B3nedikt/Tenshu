#!/usr/bin/env python3
"""Tests for scripts/check-test-wallclock.py, check-test-koin.py and check-test-graphs.py: what each flags.

    python3 scripts/test_test_hygiene_checks.py
"""
import importlib.util
import os
import sys
import unittest

sys.dont_write_bytecode = True
HERE = os.path.dirname(os.path.abspath(__file__))


def load(name, file):
    spec = importlib.util.spec_from_file_location(name, os.path.join(HERE, file))
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


wallclock = load("check_test_wallclock", "check-test-wallclock.py")
koin = load("check_test_koin", "check-test-koin.py")
graphs = load("check_test_graphs", "check-test-graphs.py")


def kinds(text):
    return [kind for _, kind, _ in wallclock.flagged_lines(text)]


class WallClockTest(unittest.TestCase):
    def test_an_elapsed_bound_is_flagged(self):
        self.assertEqual(["bound"], kinds('    assertTrue(tookMs < 1_500, "the drain")'))
        self.assertEqual(["bound"], kinds("    assertTrue(started.elapsedNow().inWholeMilliseconds < 4_000)"))

    def test_sleeps_and_duration_budgets_are_flagged(self):
        self.assertEqual(["sleep"], kinds("        Thread.sleep(100)"))
        self.assertEqual(["sleep"], kinds("        usleep(100_000u)"))
        self.assertEqual(["duration"], kinds('    val limit = Duration.parse("1s")'))
        self.assertEqual(["sleep"], kinds("        withContext(Dispatchers.Default) { delay(7_500) }"))

    def test_a_runTest_timeout_is_a_hang_guard_not_a_bound(self):
        self.assertEqual([], kinds('fun t() = runTest(timeout = Duration.parse("20s")) {'))

    def test_words_in_a_message_or_comment_are_not_code(self):
        self.assertEqual([], kinds('    assertEquals(3, n, "it took < 2 s before")'))
        self.assertEqual([], kinds("    // Thread.sleep(100) would race here"))

    def test_a_written_reason_exempts_the_line_or_the_next(self):
        self.assertEqual([], kinds("    assertTrue(tookMs < 3_000) // wall-clock: cut to 2 s, not 10 s"))
        self.assertEqual([], kinds("    // wall-clock: the watchdog is the subject\n    assertTrue(tookMs < 3_000)"))


class KoinTest(unittest.TestCase):
    def problems(self, text):
        return koin.problems("T.kt", text)

    def test_a_start_with_a_teardown_stop_is_clean(self):
        self.assertEqual([], self.problems(
            "class T {\n    @BeforeTest\n    fun up() {\n        startKoin { }\n    }\n\n"
            "    @AfterTest\n    fun down() = stopKoin()\n}\n"))

    def test_a_start_without_any_stop_leaks(self):
        found = self.problems("class T {\n    @Test\n    fun t() {\n        startKoin { }\n    }\n}\n")
        self.assertEqual(1, len(found))
        self.assertIn("never stops it", found[0])

    def test_the_composable_KoinApplication_is_a_start(self):
        self.assertEqual(1, len(self.problems("class T {\n    @Test\n    fun t() {\n        KoinApplication(application = {}) { }\n    }\n}\n")))

    def test_a_stop_before_a_start_in_setup_absorbs_a_leak(self):
        found = self.problems(
            "class T {\n    @Before\n    fun up() {\n        stopKoin()\n        val x = 1\n        startKoin { }\n    }\n\n"
            "    @After\n    fun down() {\n        stopKoin()\n    }\n}\n")
        self.assertEqual(1, len(found))
        self.assertIn("absorbs", found[0])

    def test_a_test_may_replace_the_koin_its_own_setup_started(self):
        self.assertEqual([], self.problems(
            "class T {\n    @Before\n    fun up() {\n        startKoin { }\n    }\n\n"
            "    @Test\n    fun swaps() {\n        val repo = object : R {\n            override fun f() = 1\n        }\n"
            "        stopKoin()\n        startKoin { }\n    }\n\n"
            "    @After\n    fun down() = stopKoin()\n}\n"))

    def test_an_isolated_koinApplication_is_not_a_start(self):
        self.assertEqual([], self.problems("class T {\n    val app = koinApplication { }\n}\n"))


class TestGraphsTest(unittest.TestCase):
    def problems(self, text):
        return graphs.problems("T.kt", text)

    ASSEMBLES = "    @Test\n    fun t() {\n        val a = PhotosLocalRuntime.assemble(dir, storage)\n    }\n"

    def test_an_assembling_class_with_no_AfterTest_fails(self):
        found = self.problems("class T {\n" + self.ASSEMBLES + "}\n")
        self.assertEqual(1, len(found))
        self.assertIn("class T", found[0])
        self.assertIn("no @AfterTest", found[0])

    def test_an_AfterTest_without_stopAll_fails(self):
        found = self.problems(
            "class T {\n    @AfterTest\n    fun down() {\n        store.close()\n    }\n\n" + self.ASSEMBLES + "}\n")
        self.assertEqual(1, len(found))
        self.assertIn("does not end with TestGraphs.stopAll()", found[0])

    def test_stopAll_before_other_teardown_fails(self):
        self.assertEqual(1, len(self.problems(
            "class T {\n    @AfterTest\n    fun down() {\n        TestGraphs.stopAll()\n        store.close()\n    }\n\n"
            + self.ASSEMBLES + "}\n")))

    def test_stopAll_last_in_AfterTest_passes(self):
        self.assertEqual([], self.problems(
            "class T {\n    @AfterTest\n    fun down() = runBlocking {\n        store.close()\n"
            "        TestGraphs.stopAll() // last\n    }\n\n" + self.ASSEMBLES + "}\n"))
        self.assertEqual([], self.problems(
            "class T {\n    @AfterTest\n    fun stopTestGraphs() = TestGraphs.stopAll()\n\n" + self.ASSEMBLES + "}\n"))

    def test_every_assembling_shape_counts(self):
        for call in ("DriveLocalRuntime.install(photos)", "runtime.assembleBase(secureStorage = s)",
                     "FirstPartyLocalRuntime(config)"):
            text = "class T {\n    @Test\n    fun t() {\n        " + call + "\n    }\n}\n"
            self.assertEqual(1, len(self.problems(text)), call)

    def test_installRealRuntime_is_not_an_assembly(self):
        # It builds its own Koin graph, which TestGraphs never tracks: the stop would stop nothing.
        self.assertEqual([], self.problems("class T {\n    @Test\n    fun t() {\n        installRealRuntime()\n    }\n}\n"))

    def after(self, body):
        return self.problems("class T {\n    @AfterTest\n" + body + "\n\n" + self.ASSEMBLES + "}\n")

    def test_a_stop_that_is_not_the_last_statement_fails(self):
        for body in ("    fun down() {\n        TestGraphs.stopAll(); store.close()\n    }",
                     "    fun down() { TestGraphs.stopAll(); store.close() }",
                     "    fun down() {\n        store.close()\n        if (x) TestGraphs.stopAll()\n    }",
                     "    fun down() {\n        if (x) {\n            TestGraphs.stopAll()\n        }\n    }",
                     "    fun down() = if (x) TestGraphs.stopAll() else Unit",
                     "    fun down() = TestGraphs.stopAll().let(::closeStore)"):
            self.assertEqual(1, len(self.after(body)), body)

    def test_a_stop_last_in_finally_runBlocking_or_on_the_next_line_passes(self):
        for body in ("    fun down() {\n        try {\n            store.close()\n        } finally {\n"
                     "            TestGraphs.stopAll()\n        }\n    }",
                     "    fun down() {\n        runBlocking { store.close(); TestGraphs.stopAll() }\n    }",
                     "    fun down() = runTest {\n        store.close()\n        TestGraphs.stopAll()\n    }",
                     "    fun down() =\n        TestGraphs.stopAll()",
                     "    fun down() { store.close(); TestGraphs.stopAll() }",
                     "    fun down(f: () -> Unit = {}) = TestGraphs.stopAll()"):
            self.assertEqual([], self.after(body), body)

    def test_a_nested_class_s_AfterTest_does_not_count(self):
        found = self.problems("class T {\n    class Inner {\n        @AfterTest\n        fun down() = TestGraphs.stopAll()\n"
                              "    }\n\n" + self.ASSEMBLES + "}\n")
        self.assertEqual(1, len(found))
        self.assertIn("no @AfterTest", found[0])

    def test_two_AfterTests_fail(self):
        found = self.after("    fun stop() = TestGraphs.stopAll()\n\n    @AfterTest\n    fun close() = store.close()")
        self.assertEqual(1, len(found))
        self.assertIn("2 @AfterTest", found[0])

    def test_an_annotated_class_or_an_object_is_seen(self):
        for head in ("@OptIn(X::class) class T {\n", "object T {\n", "final class T {\n"):
            self.assertEqual(1, len(self.problems(head + self.ASSEMBLES + "}\n")), head)

    def test_unbalanced_braces_fail_closed(self):
        for text in ("class T {\n    val j = \"\"\"\n{\n\"\"\"\n" + self.ASSEMBLES + "}\n",
                     "class T {\n" + self.ASSEMBLES + "}\n}\n"):
            found = self.problems(text)
            self.assertEqual(1, len(found), text)
            self.assertIn("do not balance", found[0])

    def test_a_char_literal_quote_does_not_open_a_string(self):
        self.assertEqual(1, len(self.problems(
            "class T {\n    @Test\n    fun t() {\n        val q = '\"'; val b = foo(\"{\")\n"
            "        PhotosLocalRuntime.assemble(dir)\n    }\n}\n")))

    def test_a_top_level_helper_obliges_the_test_class(self):
        found = self.problems(
            "private fun runtime() = FirstPartyLocalRuntime(config)\n\n"
            "class T {\n    @Test\n    fun t() {\n        runtime()\n    }\n}\n")
        self.assertEqual(1, len(found))
        self.assertIn("class T", found[0])

    def test_a_mention_in_a_comment_or_string_is_not_an_assembly(self):
        self.assertEqual([], self.problems(
            "class T {\n    // DriveLocalRuntime.assemble(dir) would leak\n    @Test\n    fun t() {\n"
            "        println(\"FirstPartyLocalRuntime(\")\n    }\n}\n"))


if __name__ == "__main__":
    unittest.main()
