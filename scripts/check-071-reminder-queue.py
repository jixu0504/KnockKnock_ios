"""Exercise the production queue reconciler offline, with no notification permission."""
import subprocess
from pathlib import Path
source = (Path(__file__).resolve().parents[1] / 'ios/KnockKnock/App/AutomationBackgroundTasks.swift').read_text()
start = source.index("struct OutingAlertDiff {")
checks = """
let key = OutingAlertDiff.prefix
let initial = OutingAlertDiff(times:"0,100,110,110,210,abc,9999999999",existing:["private"],now:100)
precondition(initial.add == [110,210] && initial.remove.isEmpty)
let second = OutingAlertDiff(times:"110,210",existing:[key+"110",key+"210","private"],now:100)
precondition(second.add.isEmpty && second.remove.isEmpty)
let moved = OutingAlertDiff(times:"230",existing:[key+"110","private"],now:100)
precondition(moved.add == [230] && moved.remove == [key+"110"])
let cancelled = OutingAlertDiff(times:"",existing:[key+"230","private"],now:100)
precondition(cancelled.add.isEmpty && cancelled.remove == [key+"230"])
let full = OutingAlertDiff(times:"210",existing:(1...60).map { String($0) },now:100)
precondition(full.add.isEmpty && full.remove.isEmpty)
let many = OutingAlertDiff(times:(110...140).map {String($0)}.joined(separator:","),existing:[],now:100)
precondition(many.add.count == 12)
print("PASS 6 reminder cases")
"""
subprocess.run(["swift", "-"], input=source[start:]+checks, text=True, check=True)
