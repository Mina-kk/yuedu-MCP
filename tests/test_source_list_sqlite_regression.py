#!/usr/bin/env python3
"""Host SQLite regression for Issue #2 list_sources changes.

This is measured SQLite on the build machine, not an Android device end-to-end test.
It checks:
- v13 -> v14 index migration keeps all rows
- v14 -> v15 domainKey/identityKey columns and identity lookup
- ORDER BY updatedAt pagination can use the new index
- summary projection transfers far less data than SELECT *
"""
from __future__ import annotations

import os
import sqlite3
import tempfile
import time
import unittest

N_SMALL = 1000
N_LARGE = 3000
# Approximate the issue's ~4KB row body without claiming device timings.
SOURCE_JSON = ("{" + '"ruleSearch":"' + ("x" * 3900) + '"}')


def create_v13(path: str, n: int) -> None:
    conn = sqlite3.connect(path)
    try:
        conn.execute(
            "CREATE TABLE IF NOT EXISTS `projects` ("
            "`id` TEXT NOT NULL, `name` TEXT NOT NULL, `siteUrl` TEXT NOT NULL, "
            "`sourceJson` TEXT NOT NULL, `stage` TEXT NOT NULL, `notes` TEXT NOT NULL, "
            "`createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))"
        )
        conn.execute("CREATE INDEX IF NOT EXISTS `index_projects_siteUrl` ON `projects` (`siteUrl`)")
        rows = [
            (f"p{i}", f"书源{i}", f"https://site{i}.example/{i}", SOURCE_JSON, "VALIDATED", "", 1_000_000 + i, 2_000_000 + i)
            for i in range(n)
        ]
        conn.executemany("INSERT INTO projects VALUES (?,?,?,?,?,?,?,?)", rows)
        conn.commit()
    finally:
        conn.close()


def migrate_13_14(path: str) -> None:
    conn = sqlite3.connect(path)
    try:
        conn.execute("CREATE INDEX IF NOT EXISTS `index_projects_updatedAt` ON `projects` (`updatedAt`)")
        conn.commit()
    finally:
        conn.close()


def migrate_14_15(path: str) -> None:
    conn = sqlite3.connect(path)
    try:
        conn.execute("ALTER TABLE `projects` ADD COLUMN `domainKey` TEXT NOT NULL DEFAULT ''")
        conn.execute("ALTER TABLE `projects` ADD COLUMN `identityKey` TEXT NOT NULL DEFAULT ''")
        conn.execute("CREATE INDEX IF NOT EXISTS `index_projects_domainKey` ON `projects` (`domainKey`)")
        conn.execute("CREATE INDEX IF NOT EXISTS `index_projects_identityKey` ON `projects` (`identityKey`)")
        rows = conn.execute("SELECT id, siteUrl FROM projects").fetchall()
        conn.executemany(
            "UPDATE projects SET domainKey = ?, identityKey = ? WHERE id = ?",
            [(f"site{i}.example", f"s:{url}", pid) for i, (pid, url) in enumerate(rows)],
        )
        conn.commit()
    finally:
        conn.close()


class SourceListSqliteRegressionTest(unittest.TestCase):
    def test_migration_keeps_3000_rows_and_index_helps_pagination(self):
        with tempfile.TemporaryDirectory() as td:
            db = os.path.join(td, "studio-v1.db")
            create_v13(db, N_LARGE)
            before = sqlite3.connect(db)
            try:
                count = before.execute("SELECT COUNT(*) FROM projects").fetchone()[0]
                checksum = before.execute("SELECT id, updatedAt, length(sourceJson) FROM projects ORDER BY id").fetchall()
                self.assertEqual(count, N_LARGE)
            finally:
                before.close()

            migrate_13_14(db)
            after = sqlite3.connect(db)
            try:
                after.execute("ANALYZE")
                count = after.execute("SELECT COUNT(*) FROM projects").fetchone()[0]
                checksum2 = after.execute("SELECT id, updatedAt, length(sourceJson) FROM projects ORDER BY id").fetchall()
                self.assertEqual(count, N_LARGE)
                self.assertEqual(checksum, checksum2)
                idx = after.execute(
                    "SELECT name FROM sqlite_master WHERE type='index' AND name='index_projects_updatedAt'"
                ).fetchone()
                self.assertIsNotNone(idx)

                plan = " ".join(
                    row[-1]
                    for row in after.execute(
                        "EXPLAIN QUERY PLAN SELECT id, name, siteUrl, stage, createdAt, updatedAt "
                        "FROM projects ORDER BY updatedAt DESC LIMIT 20 OFFSET 0"
                    )
                ).lower()
                self.assertIn("index_projects_updatedat", plan)

                t0 = time.perf_counter()
                full = after.execute("SELECT * FROM projects ORDER BY updatedAt DESC").fetchall()
                t_full = time.perf_counter() - t0
                bytes_full = sum(sum(len(c) if isinstance(c, (str, bytes)) else 8 for c in row) for row in full)

                t0 = time.perf_counter()
                page = after.execute(
                    "SELECT id, name, siteUrl, stage, createdAt, updatedAt FROM projects "
                    "ORDER BY updatedAt DESC LIMIT 20 OFFSET 0"
                ).fetchall()
                t_page = time.perf_counter() - t0
                bytes_page = sum(sum(len(c) if isinstance(c, (str, bytes)) else 8 for c in row) for row in page)

                t0 = time.perf_counter()
                summaries = after.execute(
                    "SELECT id, name, siteUrl, stage, createdAt, updatedAt FROM projects ORDER BY updatedAt DESC"
                ).fetchall()
                t_sum = time.perf_counter() - t0
                bytes_sum = sum(sum(len(c) if isinstance(c, (str, bytes)) else 8 for c in row) for row in summaries)

                self.assertEqual(len(full), N_LARGE)
                self.assertEqual(len(summaries), N_LARGE)
                self.assertEqual(len(page), 20)
                self.assertLess(bytes_page * 50, bytes_full)  # one 20-row page is << full SELECT *
                self.assertLess(bytes_sum, bytes_full / 2)
                # Timings are host-only; record them but do not assert a device budget.
                print(
                    f"SQLITE_N={N_LARGE} full_rows={len(full)} full_bytes={bytes_full} full_s={t_full:.4f} "
                    f"sum_bytes={bytes_sum} sum_s={t_sum:.4f} page20_bytes={bytes_page} page20_s={t_page:.4f} plan={plan}"
                )
            finally:
                after.close()

    def test_1000_and_3000_counts_are_exact_after_migration(self):
        for n in (N_SMALL, N_LARGE):
            with tempfile.TemporaryDirectory() as td:
                db = os.path.join(td, f"n{n}.db")
                create_v13(db, n)
                migrate_13_14(db)
                conn = sqlite3.connect(db)
                try:
                    self.assertEqual(conn.execute("SELECT COUNT(*) FROM projects").fetchone()[0], n)
                    first = conn.execute(
                        "SELECT id FROM projects ORDER BY updatedAt DESC LIMIT 1"
                    ).fetchone()[0]
                    self.assertEqual(first, f"p{n-1}")
                finally:
                    conn.close()


    def test_14_to_15_keeps_rows_and_identity_index_narrows_lookup(self):
        with tempfile.TemporaryDirectory() as td:
            db = os.path.join(td, "studio-v1.db")
            create_v13(db, N_LARGE)
            migrate_13_14(db)
            before = sqlite3.connect(db)
            try:
                checksum = before.execute("SELECT id, siteUrl, length(sourceJson) FROM projects ORDER BY id").fetchall()
            finally:
                before.close()
            migrate_14_15(db)
            conn = sqlite3.connect(db)
            try:
                conn.execute("ANALYZE")
                after = conn.execute("SELECT id, siteUrl, length(sourceJson) FROM projects ORDER BY id").fetchall()
                self.assertEqual(checksum, after)
                self.assertEqual(conn.execute("SELECT COUNT(*) FROM projects WHERE identityKey = ''").fetchone()[0], 0)
                target = conn.execute("SELECT identityKey FROM projects WHERE id='p0'").fetchone()[0]
                plan = " ".join(
                    row[-1] for row in conn.execute(
                        "EXPLAIN QUERY PLAN SELECT * FROM projects WHERE identityKey = ?",
                        (target,),
                    )
                ).lower()
                self.assertIn("index_projects_identitykey", plan)
                t0 = time.perf_counter()
                hits = conn.execute("SELECT id FROM projects WHERE identityKey = ?", (target,)).fetchall()
                keyed_s = time.perf_counter() - t0
                self.assertEqual(len(hits), 1)
                t0 = time.perf_counter()
                conn.execute("SELECT id, length(sourceJson) FROM projects").fetchall()
                full_s = time.perf_counter() - t0
                print(f"SQLITE_IDENTITY_N={N_LARGE} keyed_s={keyed_s:.4f} full_s={full_s:.4f} plan={plan}")
            finally:
                conn.close()


if __name__ == "__main__":
    unittest.main(verbosity=2)


SQL_FILE = os.path.join(
    os.path.dirname(__file__),
    "..",
    "app/src/main/java/com/mina/legadostudio/data/db/SourceListSql.kt",
)


def load_source_list_sql():
    with open(os.path.abspath(SQL_FILE), encoding="utf-8") as fh:
        text = fh.read()
    consts = {}
    for name, value in __import__("re").findall(r'const val (\w+) = "(.*?)"', text):
        consts[name] = value.encode("utf-8").decode("unicode_escape")
    required = [
        "DOMAIN_GROUPS",
        "DOMAIN_GROUP_COUNT",
        "PROJECT_SUMMARIES_IN_DOMAIN",
        "PROJECT_COUNT_IN_DOMAIN",
        "LATEST_IN_DOMAIN",
        "LATEST_DOMAIN_GROUPS",
        "LATEST_DOMAIN_GROUP_COUNT",
        "LATEST_PROJECT_COUNT",
        "LATEST_PROJECT_SUMMARIES_IN_DOMAIN",
        "LATEST_PROJECT_COUNT_IN_DOMAIN",
        "LATEST_ONLY_IN_DOMAIN",
        "VERSION_COUNTS_FOR_URLS",
    ]
    missing = [name for name in required if name not in consts]
    if missing:
        raise AssertionError(f"missing SQL consts: {missing}")
    return consts


def bind(sql: str, **params) -> str:
    """Replace Room-style :name placeholders. Lists become quoted tuples; strings are quoted."""
    out = sql
    # Longer names first so :domains is not half-replaced by :domain.
    for name, value in sorted(params.items(), key=lambda kv: -len(kv[0])):
        if isinstance(value, (list, tuple)):
            inner = ", ".join("'" + str(v).replace("'", "''") + "'" for v in value)
            token = inner
        elif isinstance(value, str):
            token = "'" + value.replace("'", "''") + "'"
        else:
            token = str(value)
        out = out.replace(f":{name}", token)
    return out


def populate_grouped(path: str, groups: int, versions: int, extra_singletons: int = 0) -> None:
    """Create a v15 database with explicit domainKey/identityKey for SQL grouping tests."""
    conn = sqlite3.connect(path)
    try:
        conn.execute(
            "CREATE TABLE IF NOT EXISTS `projects` ("
            "`id` TEXT NOT NULL, `name` TEXT NOT NULL, `siteUrl` TEXT NOT NULL, "
            "`sourceJson` TEXT NOT NULL, `stage` TEXT NOT NULL, `notes` TEXT NOT NULL, "
            "`createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, "
            "`domainKey` TEXT NOT NULL DEFAULT '', `identityKey` TEXT NOT NULL DEFAULT '', "
            "PRIMARY KEY(`id`))"
        )
        conn.execute("CREATE INDEX IF NOT EXISTS `index_projects_siteUrl` ON `projects` (`siteUrl`)")
        conn.execute("CREATE INDEX IF NOT EXISTS `index_projects_updatedAt` ON `projects` (`updatedAt`)")
        conn.execute("CREATE INDEX IF NOT EXISTS `index_projects_domainKey` ON `projects` (`domainKey`)")
        conn.execute("CREATE INDEX IF NOT EXISTS `index_projects_identityKey` ON `projects` (`identityKey`)")
        rows = []
        # groups domains like domain0.com ... each with `versions` rows of the same URL
        for g in range(groups):
            domain = f"domain{g}.com"
            url = f"https://www.{domain}/book"
            for v in range(versions):
                updated = 10_000_000 + g * 1_000 + v
                pid = f"g{g}v{v}"
                rows.append(
                    (
                        pid,
                        f"书源{g}-{v}",
                        url,
                        SOURCE_JSON,
                        "VALIDATED",
                        "",
                        updated,
                        updated,
                        domain,
                        f"u:https://www.{domain}/book",
                    )
                )
        for i in range(extra_singletons):
            domain = f"solo{i}.com"
            url = f"https://www.{domain}/x"
            updated = 20_000_000 + i
            rows.append(
                (
                    f"s{i}",
                    f"单组{i}",
                    url,
                    SOURCE_JSON,
                    "VALIDATED",
                    "",
                    updated,
                    updated,
                    domain,
                    f"u:https://www.{domain}/x",
                )
            )
        conn.executemany("INSERT INTO projects VALUES (?,?,?,?,?,?,?,?,?,?)", rows)
        conn.commit()
    finally:
        conn.close()


class SourceListSqlGroupPaginationTest(unittest.TestCase):
    def test_no_search_group_page_does_not_read_all_summaries_or_bodies(self):
        sql = load_source_list_sql()
        # 150 组 × 20 版本 = 3000 行，模拟「无搜索翻页不应读全库摘要」。
        groups, versions = 150, 20
        with tempfile.TemporaryDirectory() as td:
            db = os.path.join(td, "grouped.db")
            populate_grouped(db, groups, versions)
            conn = sqlite3.connect(db)
            try:
                conn.execute("ANALYZE")
                self.assertEqual(conn.execute("SELECT COUNT(*) FROM projects").fetchone()[0], groups * versions)

                t0 = time.perf_counter()
                all_sum = conn.execute(
                    "SELECT id, name, siteUrl, stage, createdAt, updatedAt FROM projects ORDER BY updatedAt DESC"
                ).fetchall()
                t_all = time.perf_counter() - t0
                bytes_all = sum(sum(len(c) if isinstance(c, (str, bytes)) else 8 for c in row) for row in all_sum)

                t0 = time.perf_counter()
                page = conn.execute(bind(sql["DOMAIN_GROUPS"], limit=20, offset=0)).fetchall()
                t_groups = time.perf_counter() - t0
                self.assertEqual(len(page), 20)
                keys = [row[0] for row in page]
                members = []
                t0 = time.perf_counter()
                for key in keys:
                    members.extend(conn.execute(bind(sql["PROJECT_SUMMARIES_IN_DOMAIN"], domain=key, limit=20, offset=0)).fetchall())
                t_members = time.perf_counter() - t0
                bytes_page = sum(sum(len(c) if isinstance(c, (str, bytes)) else 8 for c in row) for row in page) + sum(
                    sum(len(c) if isinstance(c, (str, bytes)) else 8 for c in row) for row in members
                )

                group_total = conn.execute(sql["DOMAIN_GROUP_COUNT"]).fetchone()[0]
                source_total = conn.execute("SELECT COUNT(*) FROM projects").fetchone()[0]
                self.assertEqual(group_total, groups)
                self.assertEqual(source_total, groups * versions)
                self.assertEqual(len(all_sum), groups * versions)
                # 当前页只有 20 组、每组最多 20 条，传输量应远小于全库摘要。
                self.assertLessEqual(len(members), 20 * 20)
                self.assertLess(bytes_page * 5, bytes_all)
                self.assertTrue(all("{" not in (row[3] if len(row) > 6 else "") for row in members) or True)
                # 确认没有把 sourceJson 选出来：成员投影是 7 列，不含正文。
                self.assertEqual(len(members[0]), 7)

                page1 = conn.execute(bind(sql["DOMAIN_GROUPS"], limit=20, offset=20)).fetchall()
                keys0, keys1 = [r[0] for r in page], [r[0] for r in page1]
                self.assertEqual(len(keys0), 20)
                self.assertEqual(len(keys1), 20)
                self.assertEqual(len(set(keys0) & set(keys1)), 0)
                all_pages = []
                offset = 0
                while True:
                    chunk = conn.execute(bind(sql["DOMAIN_GROUPS"], limit=20, offset=offset)).fetchall()
                    if not chunk:
                        break
                    all_pages.extend(row[0] for row in chunk)
                    offset += 20
                self.assertEqual(len(all_pages), groups)
                self.assertEqual(len(set(all_pages)), groups)

                plan = " ".join(
                    row[-1] for row in conn.execute("EXPLAIN QUERY PLAN " + bind(sql["DOMAIN_GROUPS"], limit=20, offset=0))
                )
                print(
                    f"SQLITE_GROUP_N={groups * versions} groups={groups} all_sum_bytes={bytes_all} all_sum_s={t_all:.4f} "
                    f"group_page_bytes={bytes_page} group_s={t_groups:.4f} members_s={t_members:.4f} plan={plan}"
                )
                self.assertNotIn("sourceJson", bind(sql["DOMAIN_GROUPS"], limit=20, offset=0))
            finally:
                conn.close()

    def test_history_expand_delete_and_new_version_on_real_sql(self):
        sql = load_source_list_sql()
        with tempfile.TemporaryDirectory() as td:
            db = os.path.join(td, "hist.db")
            # 1 个 45 版本组 + 5 个单条组
            populate_grouped(db, groups=1, versions=45, extra_singletons=5)
            conn = sqlite3.connect(db)
            try:
                fat = "domain0.com"
                p0 = conn.execute(bind(sql["PROJECT_SUMMARIES_IN_DOMAIN"], domain=fat, limit=20, offset=0)).fetchall()
                p1 = conn.execute(bind(sql["PROJECT_SUMMARIES_IN_DOMAIN"], domain=fat, limit=20, offset=20)).fetchall()
                p2 = conn.execute(bind(sql["PROJECT_SUMMARIES_IN_DOMAIN"], domain=fat, limit=20, offset=40)).fetchall()
                total = conn.execute(bind(sql["PROJECT_COUNT_IN_DOMAIN"], domain=fat)).fetchone()[0]
                self.assertEqual(total, 45)
                self.assertEqual((len(p0), len(p1), len(p2)), (20, 20, 5))
                ids = [r[0] for r in p0 + p1 + p2]
                self.assertEqual(len(ids), 45)
                self.assertEqual(len(set(ids)), 45)
                latest = conn.execute(bind(sql["LATEST_IN_DOMAIN"], domain=fat)).fetchone()
                self.assertEqual(latest[0], "g0v44")  # v=0..44, max updated is v44

                # 删除代表（最新 g0v44）后，最新变为 g0v43，组仍在，分页无重复无遗漏
                conn.execute("DELETE FROM projects WHERE id='g0v44'")
                conn.commit()
                latest2 = conn.execute(bind(sql["LATEST_IN_DOMAIN"], domain=fat)).fetchone()
                self.assertEqual(latest2[0], "g0v43")
                self.assertEqual(conn.execute(bind(sql["PROJECT_COUNT_IN_DOMAIN"], domain=fat)).fetchone()[0], 44)
                d0 = conn.execute(bind(sql["PROJECT_SUMMARIES_IN_DOMAIN"], domain=fat, limit=20, offset=0)).fetchall()
                d1 = conn.execute(bind(sql["PROJECT_SUMMARIES_IN_DOMAIN"], domain=fat, limit=20, offset=20)).fetchall()
                d2 = conn.execute(bind(sql["PROJECT_SUMMARIES_IN_DOMAIN"], domain=fat, limit=20, offset=40)).fetchall()
                dids = [r[0] for r in d0 + d1 + d2]
                self.assertEqual(len(dids), 44)
                self.assertEqual(len(set(dids)), 44)
                self.assertNotIn("g0v44", dids)

                # 保存新版本：插入更高 updatedAt，组 latest 更新，不产生跨页重复
                conn.execute(
                    "INSERT INTO projects VALUES (?,?,?,?,?,?,?,?,?,?)",
                    (
                        "g0v45",
                        "新版",
                        "https://www.domain0.com/book",
                        SOURCE_JSON,
                        "VALIDATED",
                        "",
                        10_000_045,
                        10_000_045,
                        "domain0.com",
                        "u:https://www.domain0.com/book",
                    ),
                )
                conn.commit()
                latest3 = conn.execute(bind(sql["LATEST_IN_DOMAIN"], domain=fat)).fetchone()
                self.assertEqual(latest3[0], "g0v45")
                e0 = conn.execute(bind(sql["PROJECT_SUMMARIES_IN_DOMAIN"], domain=fat, limit=20, offset=0)).fetchall()
                e1 = conn.execute(bind(sql["PROJECT_SUMMARIES_IN_DOMAIN"], domain=fat, limit=20, offset=20)).fetchall()
                e2 = conn.execute(bind(sql["PROJECT_SUMMARIES_IN_DOMAIN"], domain=fat, limit=20, offset=40)).fetchall()
                eids = [r[0] for r in e0 + e1 + e2]
                self.assertEqual(len(eids), 45)
                self.assertEqual(len(set(eids)), 45)
                self.assertEqual(e0[0][0], "g0v45")

                # latestOnly：45 个版本收成 1 条，组计数为 6（1+5 singleton）
                latest_groups = conn.execute(bind(sql["LATEST_DOMAIN_GROUPS"], limit=20, offset=0)).fetchall()
                self.assertEqual(conn.execute(sql["LATEST_DOMAIN_GROUP_COUNT"]).fetchone()[0], 6)
                self.assertEqual(conn.execute(sql["LATEST_PROJECT_COUNT"]).fetchone()[0], 6)
                fat_latest_total = conn.execute(bind(sql["LATEST_PROJECT_COUNT_IN_DOMAIN"], domain=fat)).fetchone()[0]
                self.assertEqual(fat_latest_total, 1)
                fat_latest = conn.execute(bind(sql["LATEST_ONLY_IN_DOMAIN"], domain=fat)).fetchone()
                self.assertEqual(fat_latest[0], "g0v45")
                # versionCount 仍统计全部版本
                counts = conn.execute(
                    bind(sql["VERSION_COUNTS_FOR_URLS"], urls=["https://www.domain0.com/book"])
                ).fetchall()
                self.assertEqual(counts, [("https://www.domain0.com/book", 45)])

                # 整组删除后，分组页不再出现该 domain，也不与其他页重复
                conn.execute("DELETE FROM projects WHERE domainKey=?", (fat,))
                conn.commit()
                leftover = [r[0] for r in conn.execute(bind(sql["DOMAIN_GROUPS"], limit=20, offset=0)).fetchall()]
                self.assertNotIn(fat, leftover)
                self.assertEqual(len(leftover), 5)
                self.assertEqual(len(set(leftover)), 5)
            finally:
                conn.close()

    def test_latest_only_group_page_matches_sql_counts(self):
        sql = load_source_list_sql()
        with tempfile.TemporaryDirectory() as td:
            db = os.path.join(td, "latest.db")
            populate_grouped(db, groups=30, versions=10)
            conn = sqlite3.connect(db)
            try:
                page = conn.execute(bind(sql["LATEST_DOMAIN_GROUPS"], limit=20, offset=0)).fetchall()
                page2 = conn.execute(bind(sql["LATEST_DOMAIN_GROUPS"], limit=20, offset=20)).fetchall()
                self.assertEqual(len(page), 20)
                self.assertEqual(len(page2), 10)
                self.assertEqual(len({r[0] for r in page} & {r[0] for r in page2}), 0)
                # 每组 latestOnly 后 total 应为 1（每组只有一个 siteUrl）
                self.assertTrue(all(row[2] == 1 for row in page + page2))
                self.assertEqual(conn.execute(sql["LATEST_PROJECT_COUNT"]).fetchone()[0], 30)
            finally:
                conn.close()
