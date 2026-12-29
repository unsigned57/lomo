#[cfg(test)]
mod tests {
    use std::{fs, path::Path, process::Command};

    use anyhow::{Context, Result, ensure};
    use lomo_xtask::{
        BenchmarkScenario, adb_install, benchmark_scenarios, repository_root,
        summarize_benchmark_files,
    };

    #[cfg(unix)]
    #[test]
    fn successful_install_requires_real_app_data_directories() -> Result<()> {
        use std::os::unix::fs::PermissionsExt as _;
        let dir = tempfile::tempdir()?;
        let adb = dir.path().join("adb");
        fs::write(
            &adb,
            r#"#!/bin/sh
set -eu
TASK_FAKE_ROOT=$(dirname "$0")
case "$3" in
  install) echo Success ;;
  shell)
    if [ "$4" = id ]; then
      if [ "$2" = emulator ]; then echo 2000; else echo 0; fi
      exit
    fi
    if [ "$2" = emulator ]; then
      test "$4" = run-as && test "$5" = com.lomo.app || exit 1
      shift 2
    fi
    test "$4" = test && test "$5" = -d && test -d "$TASK_FAKE_ROOT$6" ;;
  *) exit 2 ;;
esac
"#,
        )?;
        fs::set_permissions(&adb, fs::Permissions::from_mode(0o755))?;
        let apk = dir.path().join("app.apk");
        fs::write(&apk, [])?;
        for ready in [0, 1, 2] {
            if ready >= 1 {
                fs::create_dir_all(dir.path().join("data/user/0/com.lomo.app"))?;
            }
            if ready == 2 {
                fs::create_dir_all(dir.path().join("data/user_de/0/com.lomo.app"))?;
            }
            for target in ["device", "emulator"] {
                let result = adb_install(&adb, target, &apk);
                if ready == 2 {
                    result?;
                } else {
                    let error = result
                        .err()
                        .context("installer success accepted absent app data")?;
                    ensure!(error.to_string().contains("data directory"), "{error:#}");
                }
            }
        }
        Ok(())
    }

    #[test]
    fn benchmark_summary_rejects_missing_iteration_metrics() -> Result<()> {
        let dir = tempfile::tempdir()?;
        let path = dir.path().join("benchmarkData.json");
        for count in [2, 5] {
            let document = serde_json::json!({"benchmarks": [{
                "name": "startup", "repeatIterations": 5,
                "metrics": {"launchToReadyFirstMs": {
                    "median": 10.0, "minimum": 10.0, "maximum": 10.0,
                    "runs": vec![10.0; count],
                }},
            }]});
            fs::write(&path, serde_json::to_vec(&document)?)?;
            let result = summarize_benchmark_files(std::slice::from_ref(&path), "startup");
            if count == 5 {
                ensure!(
                    result?.pointer("/metrics/launchToReadyFirstMs/runs")
                        == Some(&serde_json::json!(5))
                );
            } else {
                let error = result.err().context("partial metrics were accepted")?;
                ensure!(error.to_string().contains("2/5"), "{error:#}");
            }
        }
        Ok(())
    }

    #[test]
    fn startup_summaries_require_the_observed_mode_and_populated_intervals() -> Result<()> {
        let dir = tempfile::tempdir()?;
        let path = dir.path().join("benchmarkData.json");
        let record = |name: &str, count: usize, keys: &[&str]| -> Result<()> {
            let mut metrics = serde_json::Map::new();
            for key in keys {
                metrics.insert(
                    (*key).to_owned(),
                    serde_json::json!({
                        "median": 2, "minimum": 2, "maximum": 2, "runs": vec![2; count]
                    }),
                );
            }
            let document = serde_json::json!({"benchmarks": [{
                "name": name, "repeatIterations": count, "metrics": metrics
            }]});
            fs::write(&path, serde_json::to_vec(&document)?)?;
            Ok(())
        };
        let initial = "timeToInitialDisplayMs";
        let hot = "hotStartToResumeMs";
        let warm = "warmStartToResumeMs";
        let cold = "coldStartToResumeMs";
        let first = "launchToFirstCardFirstMs";
        let full = "timeToFullDisplayMs";
        let page = "initialPageToReportMs";
        let ready = "launchToReadyFirstMs";
        let summarize = |name: &str| summarize_benchmark_files(std::slice::from_ref(&path), name);
        record("startupHot", 5, &[initial, hot])?;
        summarize("startupHot")?;
        record("startupWarm", 5, &[initial, warm, full, first])?;
        summarize("startupWarm")?;
        record("startup", 5, &[initial, cold, full])?;
        summarize("startup")?;
        record(
            "startupOnboarding",
            3,
            &[initial, cold, full, "onboardingToMainFirstMs"],
        )?;
        summarize("startupOnboarding")?;
        record("startupDirty", 3, &[initial, cold, first, full, page])?;
        summarize("startupDirty")?;
        record("startup", 5, &[ready, first])?;
        summarize("startup")?;
        record("workspaceReopen", 5, &["workspaceReopenFirstMs"])?;
        summarize("workspaceReopen")?;
        for (name, count, keys) in [
            ("startup", 5, vec![initial, cold]),
            ("startupWarm", 5, vec![initial, warm]),
            ("startupWarm", 5, vec![initial, warm, first]),
            (
                "startupOnboarding",
                3,
                vec![initial, cold, "onboardingToMainFirstMs"],
            ),
            ("startup", 5, vec![ready, full]),
            ("startupHot", 5, vec![initial, warm]),
            ("startupWarm", 5, vec![initial, hot, warm]),
            ("startupHot", 5, vec![initial, hot, full]),
            ("startupDirty", 3, vec![initial, cold, first, full]),
            ("startup", 5, vec![initial, cold, first, page]),
            ("startup", 5, vec![initial, cold, ready]),
            ("startupOnboarding", 3, vec![ready]),
            ("workspaceFirstIndex", 5, vec!["workspaceReopenFirstMs"]),
            ("workspaceReopen", 1, vec!["workspaceReopenFirstMs"]),
        ] {
            record(name, count, &keys)?;
            ensure!(
                summarize(name).is_err(),
                "accepted {name} with {count} runs of {keys:?}"
            );
        }
        Ok(())
    }

    fn display_report(sdk: u32, benchmarks: &[serde_json::Value]) -> serde_json::Value {
        serde_json::json!({
            "context": {"build": {"version": {"sdk": sdk}}},
            "benchmarks": benchmarks
        })
    }

    #[test]
    fn benchmark_summary_extracts_sampled_metric_percentiles() -> Result<()> {
        let dir = tempfile::tempdir()?;
        let path = dir.path().join("benchmarkData.json");
        let benchmark = serde_json::json!({
            "name": "scrollLongPaging",
            "repeatIterations": 5,
            "metrics": {
                "frameCount": { "minimum": 2, "median": 2, "maximum": 2, "runs": [2, 2, 2, 2, 2] },
                "pagingRowsAdvanced": {
                    "minimum": 90, "median": 95, "maximum": 100,
                    "runs": [90, 93, 95, 99, 100]
                }
            },
            "sampledMetrics": {
                "frameDurationCpuMs": {
                    "P50": 7.2, "P90": 15.65, "P95": 18.575, "P99": 20.915,
                    "runs": [[6.0, 14.0], [6.2, 15.0], [6.4, 21.5], [5.0, 11.0], [6.0, 8.0]]
                },
                "pagingAppendNativeMs": {
                    "P50": 2, "P90": 2, "P95": 2, "P99": 2,
                    "runs": [[2,2,2], [2,2,2], [2,2,2], [2,2,2], [2,2,2]]
                }
            }
        });
        let document = display_report(30, &[benchmark]);
        fs::write(&path, serde_json::to_vec(&document)?)?;
        let result = summarize_benchmark_files(std::slice::from_ref(&path), "scrollLongPaging")?;
        ensure!(
            result.pointer("/sampled_metrics/frameDurationCpuMs/p50")
                == Some(&serde_json::json!(7.2))
        );
        ensure!(
            result.pointer("/sampled_metrics/frameDurationCpuMs/p95")
                == Some(&serde_json::json!(18.575))
        );
        ensure!(
            result.pointer("/sampled_metrics/frameDurationCpuMs/p99")
                == Some(&serde_json::json!(20.915))
        );
        ensure!(
            result.pointer("/sampled_metrics/frameDurationCpuMs/runs")
                == Some(&serde_json::json!(5))
        );
        // Identical pooled latency and sample count cannot certify three appends per run.
        for invalid in [
            serde_json::json!([[2, 2], [2, 2, 2, 2], [2, 2, 2], [2, 2, 2], [2, 2, 2]]),
            serde_json::json!([[0, 2, 2], [2, 2, 2], [2, 2, 2], [2, 2, 2], [2, 2, 2]]),
        ] {
            let mut incomplete = document.clone();
            *incomplete
                .pointer_mut("/benchmarks/0/sampledMetrics/pagingAppendNativeMs/runs")
                .context("append timings")? = invalid;
            fs::write(&path, serde_json::to_vec(&incomplete)?)?;
            let error = summarize_benchmark_files(std::slice::from_ref(&path), "scrollLongPaging")
                .err()
                .context("accepted a run without three valid append requests")?;
            ensure!(error.to_string().contains("append"), "{error:#}");
        }
        for bad in [
            serde_json::json!({}),
            serde_json::json!({"pagingRowsAdvanced": {
                "minimum": 89, "median": 95, "maximum": 100, "runs": [89, 93, 95, 99, 100]
            }}),
            serde_json::json!({"pagingRowsAdvanced": {
                "minimum": 90, "median": 95, "maximum": 100, "runs": [0, 93, 95, 99, 100]
            }}),
        ] {
            let mut incomplete = document.clone();
            let fields = incomplete
                .pointer_mut("/benchmarks/0/metrics")
                .and_then(serde_json::Value::as_object_mut)
                .context("metrics")?;
            fields.remove("pagingRowsAdvanced").context("paging rows")?;
            fields.extend(bad.as_object().context("row replacements")?.clone());
            fs::write(&path, serde_json::to_vec(&incomplete)?)?;
            ensure!(
                summarize_benchmark_files(std::slice::from_ref(&path), "scrollLongPaging").is_err(),
                "missing or incomplete paging evidence accepted: {incomplete}"
            );
        }
        Ok(())
    }

    #[test]
    fn background_scroll_requires_overlap_for_each_workload_and_iteration() -> Result<()> {
        let dir = tempfile::tempdir()?;
        let path = dir.path().join("benchmarkData.json");
        for (name, metric) in [
            ("scrollUnderBackgroundLoad", "reconcileOverlapMs"),
            ("scrollDuringSync", "syncOverlapMs"),
            ("scrollDuringMediaSweep", "mediaSweepOverlapMs"),
        ] {
            for minimum in [0, 1] {
                let report = serde_json::json!({"benchmarks": [{
                    "name": name, "repeatIterations": 3,
                    "sampledMetrics": {"underLoadDoFrameMs": {
                        "P50": 5, "P90": 5, "P95": 5, "P99": 5, "runs": [[5], [5], [5]]
                    }},
                    "metrics": {
                        "appDoFrameSumMs": {"minimum": 5, "median": 5, "maximum": 5, "runs": [5, 5, 5]},
                        metric: {"minimum": minimum, "median": 4, "maximum": 6, "runs": [4, minimum, 6]}
                    }
                }]});
                fs::write(&path, serde_json::to_vec(&report)?)?;
                let result = summarize_benchmark_files(std::slice::from_ref(&path), name);
                if minimum == 0 {
                    let error = result.err().context("zero overlap accepted")?;
                    ensure!(error.to_string().contains(metric), "{error:#}");
                } else {
                    result?;
                    let mut idle = report;
                    *idle
                        .pointer_mut("/benchmarks/0/sampledMetrics")
                        .context("frame evidence")? = serde_json::json!({});
                    fs::write(&path, serde_json::to_vec(&idle)?)?;
                    ensure!(summarize_benchmark_files(std::slice::from_ref(&path), name).is_err());
                }
            }
        }
        Ok(())
    }

    #[test]
    fn first_hit_segments_must_match_their_own_iteration() -> Result<()> {
        let dir = tempfile::tempdir()?;
        let path = dir.path().join("benchmarkData.json");
        let name = "searchPrefixFuzzy";
        let constant = |n: u64| {
            serde_json::json!({
                "minimum": n, "median": n, "maximum": n, "runs": [n, n, n]
            })
        };
        let mut report = serde_json::json!({"benchmarks": [{
            "name": name, "repeatIterations": 3, "metrics": {
                "appDoFrameSumMs": constant(48),
                "coldCacheClearFirstMs": constant(12),
                "searchWarmupFirstMs": constant(14),
                "firstFuzzyHitFirstMs": {
                    "minimum": 351, "median": 352, "maximum": 353, "runs": [351, 352, 353]
                },
                "firstFuzzyToQueryMs": constant(300),
                "firstFuzzyKeyDispatchMs": constant(10),
                "firstFuzzyDispatchToQueryMs": constant(290),
                "firstFuzzyWarmupOverlapMs": constant(0),
                "firstFuzzyNativePageMs": {
                    "minimum": 1, "median": 2, "maximum": 3, "runs": [1, 2, 3]
                },
                "firstFuzzyQueryToDrawMs": constant(20),
                "firstFuzzyDrawToObserverMs": constant(30)
            }
        }]});
        fs::write(&path, serde_json::to_vec(&report)?)?;
        summarize_benchmark_files(std::slice::from_ref(&path), name)?;
        for (key, bad) in [
            ("coldCacheClearFirstMs", 0),
            ("firstFuzzyWarmupOverlapMs", 2),
            ("firstFuzzyDispatchToQueryMs", 300),
        ] {
            let mut invalid = report.clone();
            *invalid
                .pointer_mut(&format!("/benchmarks/0/metrics/{key}"))
                .context("segment")? = constant(bad);
            fs::write(&path, serde_json::to_vec(&invalid)?)?;
            ensure!(summarize_benchmark_files(std::slice::from_ref(&path), name).is_err());
        }
        // The same median and range with a different sample order cannot certify this breakdown.
        *report
            .pointer_mut("/benchmarks/0/metrics/firstFuzzyNativePageMs/runs")
            .context("page durations")? = serde_json::json!([3, 2, 1]);
        fs::write(&path, serde_json::to_vec(&report)?)?;
        let error = summarize_benchmark_files(&[path], name)
            .err()
            .context("mixed samples accepted")?;
        ensure!(error.to_string().contains("intervals total"), "{error:#}");
        Ok(())
    }

    #[test]
    fn image_intervals_must_match_the_opening_tap_in_each_iteration() -> Result<()> {
        let dir = tempfile::tempdir()?;
        let path = dir.path().join("benchmarkData.json");
        let constant =
            |ms: u64| serde_json::json!({"minimum":ms,"median":ms,"maximum":ms,"runs":[ms,ms,ms]});
        for (name, group) in [
            ("galleryRevisit", "gallery"),
            ("galleryColdScroll", "gallery"),
            ("feedRevisit", "feed"),
        ] {
            let mut record = serde_json::json!({"benchmarks":[{"name":name,"repeatIterations":3,
                "metrics":{
                    "appDoFrameSumMs":constant(10), (format!("{group}FirstImageFirstMs")):constant(1000),
                    "galleryLaunchToFeedFirstMs":constant(3200), "coldCacheClearFirstMs":constant(65)
                },
                "sampledMetrics":{(format!("{group}ScrollDoFrameMs")):{
                    "P50":1,"P90":1,"P95":1,"P99":1,"runs":[[1],[1],[1]]
                }}
            }]});
            let summarize = || summarize_benchmark_files(std::slice::from_ref(&path), name);
            fs::write(&path, serde_json::to_vec(&record)?)?;
            ensure!(
                summarize().is_err(),
                "accepted navigation time without an opening tap"
            );
            let metrics = record
                .pointer_mut("/benchmarks/0/metrics")
                .and_then(serde_json::Value::as_object_mut)
                .context("image metrics")?;
            metrics.insert(
                format!("{group}TapDeliveryMs"),
                serde_json::json!({
                    "minimum":100,"median":200,"maximum":300,"runs":[100,200,300]
                }),
            );
            metrics.insert(
                format!("{group}ReleaseToImageMs"),
                serde_json::json!({
                    "minimum":700,"median":800,"maximum":900,"runs":[900,800,700]
                }),
            );
            fs::write(&path, serde_json::to_vec(&record)?)?;
            summarize()?;
            *record
                .pointer_mut(&format!(
                    "/benchmarks/0/metrics/{group}ReleaseToImageMs/runs"
                ))
                .context("latencies")? = serde_json::json!([700, 800, 900]);
            fs::write(&path, serde_json::to_vec(&record)?)?;
            ensure!(
                summarize().is_err(),
                "paired a tap with a different iteration"
            );
        }
        Ok(())
    }

    #[test]
    fn cold_photo_feed_requires_cache_image_and_scroll_evidence() -> Result<()> {
        use serde_json::{Value, json};
        let dir = tempfile::tempdir()?;
        let path = dir.path().join("benchmarkData.json");
        let scalar = json!({"minimum":1, "median":1, "maximum":1, "runs":[1,1,1]});
        let name = "feedColdScroll";
        let valid = json!({"benchmarks":[{
            "name":name, "repeatIterations":3,
            "metrics":{"appDoFrameSumMs":scalar, "coldCacheClearFirstMs":scalar,
                "feedFirstImageFirstMs":scalar},
            "sampledMetrics":{"feedScrollDoFrameMs":{
                "P50":1, "P90":1, "P95":1, "P99":1, "runs":[[1],[1],[1]]
            }}
        }]});
        let summarize = |v: &Value| -> Result<Value> {
            fs::write(&path, serde_json::to_vec(v)?)?;
            summarize_benchmark_files(std::slice::from_ref(&path), name)
        };
        summarize(&valid)?;
        let mut zero = valid.clone();
        *zero
            .pointer_mut("/benchmarks/0/sampledMetrics/feedScrollDoFrameMs")
            .context("missing scroll metric")? = json!({
            "P50":1, "P90":1, "P95":1, "P99":1, "runs":[[1],[0],[1]]
        });
        ensure!(summarize(&zero).is_err());
        for (group, field) in [
            ("metrics", "coldCacheClearFirstMs"),
            ("metrics", "feedFirstImageFirstMs"),
            ("sampledMetrics", "feedScrollDoFrameMs"),
        ] {
            let mut missing = valid.clone();
            missing
                .pointer_mut(&format!("/benchmarks/0/{group}"))
                .and_then(Value::as_object_mut)
                .context("missing group")?
                .remove(field)
                .context("missing field")?;
            ensure!(
                summarize(&missing).is_err(),
                "accepted a report missing {field}"
            );
        }
        Ok(())
    }

    #[test]
    fn typed_draft_requires_input_delivery_and_observation_in_the_same_burst() -> Result<()> {
        let dir = tempfile::tempdir()?;
        let path = dir.path().join("benchmarkData.json");
        let name = "editorTypingAutosave";
        let constant = |n: u64| {
            serde_json::json!({
                "minimum": n, "median": n, "maximum": n, "runs": [n, n, n, n, n]
            })
        };
        let report = serde_json::json!({"benchmarks": [{
            "name": name, "repeatIterations": 5, "metrics": {
                "appDoFrameSumMs": constant(30),
                "draftKeyDispatchMs": constant(3),
                "draftDispatchToDiskMs": constant(525),
                "draftDispatchToRequestMs": constant(501),
                "draftRequestToDiskMs": constant(24),
                "draftVisibleOnDiskFirstMs": constant(528),
                "draftTypedCharacters": constant(46),
                "draftMeanKeyIntervalMs": constant(87),
                "draftMaxKeyIntervalMs": constant(101)
            }
        }]});
        fs::write(&path, serde_json::to_vec(&report)?)?;
        summarize_benchmark_files(std::slice::from_ref(&path), name)?;
        for (key, bad) in [
            ("draftTypedCharacters", 1),
            ("draftKeyDispatchMs", 20),
            ("draftDispatchToRequestMs", 525),
            ("draftRequestToDiskMs", 25),
            ("draftMaxKeyIntervalMs", 40),
            ("draftMeanKeyIntervalMs", 0),
        ] {
            let mut invalid = report.clone();
            *invalid
                .pointer_mut(&format!("/benchmarks/0/metrics/{key}"))
                .context("draft metric")? = constant(bad);
            fs::write(&path, serde_json::to_vec(&invalid)?)?;
            ensure!(summarize_benchmark_files(std::slice::from_ref(&path), name).is_err());
        }
        let ime_name = "editorImeAutosave";
        let mut ime = report.clone();
        *ime.pointer_mut("/benchmarks/0/name").context("scenario")? = serde_json::json!(ime_name);
        // Renaming an injection run cannot establish that the keyboard received touches.
        fs::write(&path, serde_json::to_vec(&ime)?)?;
        ensure!(summarize_benchmark_files(std::slice::from_ref(&path), ime_name).is_err());
        let metrics = ime
            .pointer_mut("/benchmarks/0/metrics")
            .and_then(serde_json::Value::as_object_mut)
            .context("draft metrics")?;
        metrics.insert("draftTypedCharacters".to_owned(), constant(24));
        metrics.insert("draftImeTouchDurationMs".to_owned(), constant(16));
        metrics.insert("draftImeReleaseToRequestMs".to_owned(), constant(485));
        fs::write(&path, serde_json::to_vec(&ime)?)?;
        summarize_benchmark_files(std::slice::from_ref(&path), ime_name)?;
        for (key, bad) in [
            ("draftImeTouchDurationMs", 0),
            ("draftImeReleaseToRequestMs", 501),
        ] {
            let mut invalid = ime.clone();
            *invalid
                .pointer_mut(&format!("/benchmarks/0/metrics/{key}"))
                .context("IME measurement")? = constant(bad);
            fs::write(&path, serde_json::to_vec(&invalid)?)?;
            ensure!(summarize_benchmark_files(std::slice::from_ref(&path), ime_name).is_err());
        }
        let mut mixed = report;
        *mixed
            .pointer_mut("/benchmarks/0/metrics/draftTypedCharacters")
            .context("draft length")? = serde_json::json!({
            "minimum": 46, "median": 46, "maximum": 47, "runs": [46, 46, 46, 46, 47]
        });
        fs::write(&path, serde_json::to_vec(&mixed)?)?;
        ensure!(summarize_benchmark_files(&[path], name).is_err());
        Ok(())
    }

    #[test]
    fn interaction_reports_need_frames_and_scenario_timings_in_every_round() -> Result<()> {
        use serde_json::json;
        let dir = tempfile::tempdir()?;
        let path = dir.path().join("benchmarkData.json");
        let summarize = |name: &str, count: usize, keys: &[&str]| -> Result<()> {
            let mut metrics = serde_json::Map::new();
            for key in keys {
                metrics.insert(
                    (*key).to_owned(),
                    json!({
                        "minimum": 1, "median": 1, "maximum": 1, "runs": vec![1; count],
                    }),
                );
            }
            let report = json!({"benchmarks": [{
                "name": name, "repeatIterations": count, "metrics": metrics
            }]});
            fs::write(&path, serde_json::to_vec(&report)?)?;
            summarize_benchmark_files(std::slice::from_ref(&path), name)?;
            Ok(())
        };
        let frame = "appDoFrameSumMs";
        let initial = "firstOpenFirstMs";
        let repeated = "repeatOpenFirstMs";
        summarize("drawer", 5, &[frame])?;
        for (name, key) in [
            ("widgetRefresh", "widgetReceiverMs"),
            ("shareCardRender", "shareMenuToChooserFirstMs"),
            ("syncCenterOpen", "conflictsTabToPaneFirstMs"),
        ] {
            summarize(name, 5, &[frame, key])?;
            ensure!(summarize(name, 5, &[frame]).is_err());
            ensure!(summarize(name, 5, &[key]).is_err());
        }
        for sheet in ["menu", "filterSort"] {
            summarize(sheet, 5, &[frame, initial, repeated])?;
            ensure!(summarize(sheet, 5, &[frame, initial]).is_err());
            ensure!(summarize(sheet, 5, &[frame, repeated]).is_err());
        }
        let dialog = "conflictDialogShow";
        let launch = "conflictLaunchToDialogFirstMs";
        let diff = "conflictExpandToDiffFirstMs";
        summarize(dialog, 5, &[frame, launch, diff])?;
        ensure!(summarize(dialog, 5, &[frame, launch]).is_err());
        ensure!(summarize(dialog, 5, &[frame, diff]).is_err());
        ensure!(summarize("drawer", 1, &[frame]).is_err());
        ensure!(summarize("scroll", 5, &["memoryHeapSizeLastKb"]).is_err());
        Ok(())
    }

    #[test]
    fn frame_counts_match_each_iteration_even_when_percentiles_are_unchanged() -> Result<()> {
        use serde_json::{Value, json};
        let dir = tempfile::tempdir()?;
        let path = dir.path().join("benchmarkData.json");
        let summarize = |report: &Value| -> Result<Value> {
            fs::write(&path, serde_json::to_vec(report)?)?;
            summarize_benchmark_files(std::slice::from_ref(&path), "scroll")
        };
        let benchmark = json!({
            "name": "scroll", "repeatIterations": 5,
            "metrics": {"frameCount": {"minimum": 1, "median": 1, "maximum": 2, "runs": [2, 1, 1, 1, 1]}},
            "sampledMetrics": {
                "frameDurationCpuMs": {"P50": 4, "P90": 4, "P95": 4, "P99": 4, "runs": [[4, 4], [4], [4], [4], [4]]},
                "frameOverrunMs": {"P50": -2, "P90": -2, "P95": -2, "P99": -2, "runs": [[-2, -2], [-2], [-2], [-2], [-2]]}
            }
        });
        let report = display_report(31, &[benchmark]);
        summarize(&report)?;
        for (key, replacement) in [
            ("metrics/frameCount/runs", json!([1, 2, 1, 1, 1])),
            (
                "metrics/frameCount",
                json!({"minimum": 1, "median": 1, "maximum": 1.5, "runs": [1.5, 1.5, 1, 1, 1]}),
            ),
            (
                "sampledMetrics/frameDurationCpuMs/runs",
                json!([[4], [4, 4], [4], [4], [4]]),
            ),
            (
                "sampledMetrics/frameOverrunMs/runs",
                json!([[-2], [-2, -2], [-2], [-2], [-2]]),
            ),
            (
                "sampledMetrics/frameDurationCpuMs",
                json!({"P50": 0, "P90": 0, "P95": 0, "P99": 0, "runs": [[0, 0], [0], [0], [0], [0]]}),
            ),
        ] {
            let mut bad = report.clone();
            *bad.pointer_mut(&format!("/benchmarks/0/{key}"))
                .context("metric")? = replacement;
            ensure!(summarize(&bad).is_err(), "invalid {key} accepted");
        }
        let mut mixed = report.clone();
        mixed
            .pointer_mut("/benchmarks/0/metrics")
            .and_then(Value::as_object_mut)
            .context("metrics")?
            .insert(
                "appDoFrameSumMs".to_owned(),
                json!({"minimum": 1, "median": 1, "maximum": 1, "runs": [1, 1, 1, 1, 1]}),
            );
        ensure!(summarize(&mixed).is_err());
        let mut missing_count = report.clone();
        missing_count
            .pointer_mut("/benchmarks/0/metrics")
            .and_then(Value::as_object_mut)
            .context("metrics")?
            .remove("frameCount")
            .context("count")?;
        ensure!(summarize(&missing_count).is_err());
        let mut missing_sdk = report.clone();
        missing_sdk
            .as_object_mut()
            .context("report")?
            .remove("context")
            .context("context")?;
        ensure!(summarize(&missing_sdk).is_err());
        let mut earlier = report;
        earlier
            .pointer_mut("/benchmarks/0/sampledMetrics")
            .and_then(Value::as_object_mut)
            .context("samples")?
            .remove("frameOverrunMs")
            .context("overrun")?;
        ensure!(summarize(&earlier).is_err());
        *earlier
            .pointer_mut("/context/build/version/sdk")
            .context("SDK")? = json!(30);
        summarize(&earlier)?;
        Ok(())
    }

    #[test]
    fn benchmark_summaries_reject_partial_runs_and_unrelated_records() -> Result<()> {
        let dir = tempfile::tempdir()?;
        let path = dir.path().join("benchmarkData.json");
        let name = "scroll";
        let valid = serde_json::json!({
            "name": name, "repeatIterations": 5,
            "metrics": {"frameCount": {"minimum": 1, "median": 1, "maximum": 1, "runs": [1, 1, 1, 1, 1]}},
            "sampledMetrics": {"frameDurationCpuMs": {
                "P50": 6.0, "P90": 9.2, "P95": 9.6, "P99": 9.92,
                "runs": [[4.0], [8.0], [4.0], [10.0], [6.0]]
            }}
        });
        fs::write(
            &path,
            serde_json::to_vec(&display_report(30, std::slice::from_ref(&valid)))?,
        )?;
        summarize_benchmark_files(std::slice::from_ref(&path), name)?;
        let mut other = valid.clone();
        *other.pointer_mut("/name").context("name")? = serde_json::json!("galleryColdScroll");
        let mut cases = vec![vec![other], vec![valid.clone(), valid.clone()]];
        for (field, replacement) in [
            ("runs", serde_json::json!([[4.0]])),
            ("runs", serde_json::json!([[], [4.0], [4.0], [4.0], [4.0]])),
            (
                "runs",
                serde_json::json!([[false], [4.0], [4.0], [4.0], [4.0]]),
            ),
            ("runs", serde_json::json!([4.0, 5.0, 6.0, 7.0, 8.0])),
            ("P99", serde_json::Value::Null),
            ("P95", serde_json::json!("unknown")),
            ("P95", serde_json::json!(15.0)),
            ("P99", serde_json::json!(1000.0)),
            ("P99", serde_json::json!(9.71)),
            ("P50", serde_json::json!(-10.0)),
        ] {
            let mut sample = valid.clone();
            *sample
                .pointer_mut(&format!("/sampledMetrics/frameDurationCpuMs/{field}"))
                .context("sample metric missing")? = replacement;
            cases.push(vec![sample]);
        }
        for records in cases {
            let document = display_report(30, &records);
            fs::write(&path, serde_json::to_vec(&document)?)?;
            ensure!(
                summarize_benchmark_files(std::slice::from_ref(&path), name).is_err(),
                "invalid frame evidence accepted: {document}"
            );
        }
        Ok(())
    }

    fn read(path: &Path) -> Result<String> {
        fs::read_to_string(path).with_context(|| format!("read {}", path.display()))
    }

    fn assert_device_scenarios_parse() -> Result<()> {
        for (name, expected) in [
            ("startupWarm", BenchmarkScenario::StartupWarm),
            ("startupHot", BenchmarkScenario::StartupHot),
            ("startupDirty", BenchmarkScenario::StartupDirty),
            ("startupOnboarding", BenchmarkScenario::StartupOnboarding),
            (
                "workspaceFirstIndex",
                BenchmarkScenario::WorkspaceFirstIndex,
            ),
            ("drawer", BenchmarkScenario::Drawer),
            ("filterSort", BenchmarkScenario::FilterSort),
            ("scrollTop", BenchmarkScenario::ScrollTop),
            ("tag", BenchmarkScenario::Tag),
            ("trash", BenchmarkScenario::Trash),
            ("versionHistory", BenchmarkScenario::VersionHistory),
            ("settings", BenchmarkScenario::Settings),
            ("searchClear", BenchmarkScenario::SearchClear),
            ("memoActions", BenchmarkScenario::MemoActions),
            // C-group CUJs (device-measurement-plan §3-C) — every name below needs a
            // production anchor chain plus a harness JUnit method of the same name.
            ("editorOpen", BenchmarkScenario::EditorOpen),
            ("reviewOpen", BenchmarkScenario::ReviewOpen),
            ("statsOpen", BenchmarkScenario::StatsOpen),
            ("galleryScroll", BenchmarkScenario::GalleryScroll),
            ("reelOpen", BenchmarkScenario::ReelOpen),
            ("imageViewerOpen", BenchmarkScenario::ImageViewerOpen),
            ("shareCardRender", BenchmarkScenario::ShareCardRender),
            ("widgetRefresh", BenchmarkScenario::WidgetRefresh),
            ("lanShareOpen", BenchmarkScenario::LanShareOpen),
            ("scrollLongPaging", BenchmarkScenario::ScrollLongPaging),
            ("galleryColdScroll", BenchmarkScenario::GalleryColdScroll),
            ("galleryRevisit", BenchmarkScenario::GalleryRevisit),
            (
                "scrollUnderBackgroundLoad",
                BenchmarkScenario::ScrollUnderBackgroundLoad,
            ),
            (
                "editorTypingAutosave",
                BenchmarkScenario::EditorTypingAutosave,
            ),
            ("searchPrefixFuzzy", BenchmarkScenario::SearchPrefixFuzzy),
        ] {
            let parsed = benchmark_scenarios(Some(&name.to_owned()))?;
            ensure!(parsed == vec![expected]);
            ensure!(
                expected.name() == name,
                "device scenario name must equal the JUnit method"
            );
        }
        Ok(())
    }

    #[test]
    fn scenario_slot_resolves_all_names_and_recipe_abi_token() -> Result<()> {
        let all = BenchmarkScenario::ALL.to_vec();
        ensure!(all.len() == 7);
        for argument in [None, Some("all"), Some("arm64"), Some("x86_64")] {
            let parsed = benchmark_scenarios(argument.map(str::to_owned).as_ref())?;
            ensure!(
                parsed == all,
                "argument {argument:?} must resolve to all scenarios"
            );
        }
        for (name, expected) in [
            ("startup", BenchmarkScenario::Startup),
            ("frame", BenchmarkScenario::Frame),
            ("scroll", BenchmarkScenario::Scroll),
            ("create", BenchmarkScenario::Create),
            ("expand", BenchmarkScenario::Expand),
            ("menu", BenchmarkScenario::Menu),
            ("search", BenchmarkScenario::Search),
        ] {
            let parsed = benchmark_scenarios(Some(&name.to_owned()))?;
            ensure!(parsed == vec![expected]);
            ensure!(
                expected.name() == name,
                "scenario name must equal the JUnit method"
            );
        }
        // Device-perf scenarios are individually addressable too — the same JUnit method
        // serves `just perf device cuj` and `just build android benchmark <name>`.
        assert_device_scenarios_parse()?;
        // `profileGen` is the measured baseline-profile collection entry point (P7a): it is
        // individually addressable but belongs to no sweep — `perf device profile` owns it.
        let parsed = benchmark_scenarios(Some(&"profileGen".to_owned()))?;
        ensure!(parsed == vec![BenchmarkScenario::ProfileGen]);
        for sweep in [
            BenchmarkScenario::ALL.to_vec(),
            BenchmarkScenario::DEVICE_STARTUP.to_vec(),
            BenchmarkScenario::DEVICE_CUJ.to_vec(),
        ] {
            ensure!(
                !sweep.contains(&BenchmarkScenario::ProfileGen),
                "collection must not join a measurement sweep"
            );
        }
        // `startupOnboarding` is a startup-plane scenario appended by the perf runner only
        // when a SAF corpus exists to grant — it must not join the unconditional DEVICE_*
        // constants (an onboarding measurement without a pushed corpus cannot exist) but
        // stays individually addressable for `build android benchmark`.
        for sweep in [
            BenchmarkScenario::ALL.to_vec(),
            BenchmarkScenario::DEVICE_STARTUP.to_vec(),
            BenchmarkScenario::DEVICE_CUJ.to_vec(),
        ] {
            ensure!(
                !sweep.contains(&BenchmarkScenario::StartupOnboarding),
                "onboarding is runner-appended under --corpus saf; it must not run unconditionally"
            );
        }
        // `ALL` stays the original sweep so `build android benchmark` keeps its blast radius;
        // the device planes own the expanded set.
        for scenario in BenchmarkScenario::DIRECT_CUJ {
            let name = scenario.name().to_owned();
            ensure!(BenchmarkScenario::parse(&name) == Some(scenario));
            ensure!(benchmark_scenarios(Some(&name)).is_err());
            ensure!(!BenchmarkScenario::ALL.contains(&scenario));
            ensure!(!BenchmarkScenario::DEVICE_CUJ.contains(&scenario));
        }
        ensure!(
            BenchmarkScenario::NAMED.len() == 45,
            "NAMED must cover every scenario variant (45)"
        );
        ensure!(
            benchmark_scenarios(Some(&"bogus-scenario".to_owned())).is_err(),
            "unknown scenario must fail closed"
        );
        Ok(())
    }

    #[test]
    fn cli_rejects_unknown_scenario_before_device_work() -> Result<()> {
        let output = Command::new(env!("CARGO_BIN_EXE_lomo-xtask"))
            .args(["build", "android", "benchmark", "bogus-scenario"])
            .output()?;
        ensure!(
            !output.status.success(),
            "bogus scenario must exit non-zero"
        );
        let stderr = String::from_utf8_lossy(&output.stderr);
        ensure!(
            stderr.contains("bogus-scenario"),
            "error must name the rejected scenario: {stderr}"
        );

        let output = Command::new(env!("CARGO_BIN_EXE_lomo-xtask"))
            .args(["build", "android", "benchmark", "startup", "--bogus-flag"])
            .output()?;
        ensure!(
            !output.status.success(),
            "unknown benchmark flag must exit non-zero"
        );
        let stderr = String::from_utf8_lossy(&output.stderr);
        ensure!(
            stderr.contains("--bogus-flag"),
            "error must name the rejected flag: {stderr}"
        );
        Ok(())
    }

    #[test]
    fn harness_module_wires_every_scenario_to_a_junit_method() -> Result<()> {
        let root = repository_root()?;
        let harness = root.join("apps/android/benchmark");
        let java =
            read(&harness.join("src/androidTest/java/com/lomo/benchmark/LomoMacrobenchmark.java"))?;
        for scenario in BenchmarkScenario::NAMED {
            let method = format!("public void {}()", scenario.name());
            ensure!(
                java.contains(&method),
                "LomoMacrobenchmark is missing @Test method {method}"
            );
        }
        // The SAF injection path drives the production DocumentsUI picker through this
        // driver method — it is a @Test only because instrumentation invokes it.
        ensure!(
            java.contains("public void prepareWorkspace()"),
            "LomoMacrobenchmark is missing the DocumentsUI grant driver prepareWorkspace()"
        );
        ensure!(
            java.contains("workspaceRoot") && java.contains("DEFAULT_WORKSPACE_ROOT"),
            "dirty-start mutation must target the injected workspace root"
        );
        ensure!(
            java.contains("TARGET_PACKAGE = \"com.lomo.app\""),
            "harness must measure the production package"
        );
        // P7a/P7c wiring: the measured-profile collector and the compilation-mode arg the
        // release A/B sweep drives (`partialRequire` maps to BaselineProfileMode.Require and
        // fails closed inside androidx when no profile registered). Profileable release
        // and debug targets share main-root anchors and the indexed-card scroll witness.
        for pin in [
            "BaselineProfileRule",
            "includeInStartupProfile",
            "compilationMode",
            "partialRequire",
            "BaselineProfileMode.Require",
            "scrollMemoList(scope.getDevice())",
            "scrollMemoList(device)",
            "By.scrollable(true).hasDescendant(By.res(MEMO_POSITION_ID))",
            "Until.gone(By.res(firstCardId))",
        ] {
            ensure!(
                java.contains(pin),
                "LomoMacrobenchmark missing P7 wiring: {pin}"
            );
        }
        // `includeInStartupProfile` only renames androidx's output — a single collect emits
        // exactly one artifact. `profileGen` therefore collects twice: a launch-only journey
        // pinned `true` (`*-startup-prof.txt`, the R8 dex-layout input) and the full CUJ
        // journey pinned `false` (`*-baseline-prof.txt`, the `baseline.prof` input).
        for pin in [
            "includeInStartupProfile */ true",
            "includeInStartupProfile */ false",
        ] {
            ensure!(
                java.contains(pin),
                "LomoMacrobenchmark must run both collect flavors: {pin}"
            );
        }

        let build = read(&harness.join("build.gradle.kts"))?;
        for pin in [
            "benchmark-macro-junit4",
            "EMULATOR,DEBUGGABLE",
            "testInstrumentationRunnerArguments",
        ] {
            ensure!(
                build.contains(pin),
                "benchmark build.gradle.kts missing {pin}"
            );
        }
        ensure!(
            harness.join("settings.gradle.kts").is_file(),
            "benchmark module must be a standalone Gradle project (outside the Kotlin toolchain project)"
        );
        Ok(())
    }

    #[test]
    fn xtask_wiring_pins_class_scenarios_and_ci_assembly() -> Result<()> {
        let root = repository_root()?;
        let android = read(&root.join("crates/lomo-xtask/src/android.rs"))?;
        for pin in [
            "com.lomo.benchmark.LomoMacrobenchmark",
            "connectedDebugAndroidTest",
            "benchmark_harness_assemble",
            "android.testInstrumentationRunnerArguments.class",
            // `resolve_serial` reuses an attached device or provisions the pinned
            // redroid container before measuring.
            "resolve_serial",
            "boot_redroid",
            // Every benchmark scenario rides the frame channel — a device without the
            // SF frame-completion timeline (redroid) is refused before the APK build.
            "frame_timeline_capable",
        ] {
            ensure!(
                android.contains(pin),
                "android.rs missing benchmark wiring: {pin}"
            );
        }
        let cli = read(&root.join("crates/lomo-xtask/src/cli.rs"))?;
        ensure!(
            cli.contains("--redroid"),
            "cli.rs must expose `--redroid` for benchmark container boot"
        );
        // The adb→scenario→JUnit dispatch builds `-P...class={CLASS}#{scenario.name()}`;
        // renaming either side without the other breaks instrumentation selection.
        ensure!(
            android.contains("scenario.name()"),
            "scenario dispatch must forward BenchmarkScenario::name()"
        );

        let quality = read(&root.join("crates/lomo-xtask/src/quality.rs"))?;
        ensure!(
            quality.contains("benchmark_harness_assemble"),
            "android_ci must assemble the benchmark harness for compile-level CI evidence"
        );
        Ok(())
    }
}
