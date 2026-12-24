//! Pages turned into text in a child process with limits: crafted pages
//! that make the parser or converter run away come back as None, quickly,
//! and the server is unharmed.

use nuo_server::agent::web_read::convert_in_child;
use std::path::Path;
use std::time::{Duration, Instant};

fn exe() -> &'static Path {
    Path::new(env!("CARGO_BIN_EXE_nuo-server"))
}

#[tokio::test]
async fn an_ordinary_page_is_converted() {
    let html = format!(
        "<html><body><article><h1>Title</h1><p>{}</p></article></body></html>",
        "word ".repeat(200)
    );
    let text = convert_in_child(exe(), html, "https://example.com/")
        .await
        .unwrap();
    assert!(
        text.contains("Title") && text.contains("word word"),
        "{text}"
    );
}

#[tokio::test]
async fn a_huge_page_is_cut_not_dropped() {
    // Past the child's input cap, cut inside a character; more text than is
    // kept comes back cut, with a note.
    let html = "é".repeat(3_300_000);
    let text = convert_in_child(exe(), html, "https://example.com/")
        .await
        .unwrap();
    assert!(text.ends_with("too long.]"), "{}", &text[text.len() - 60..]);
    assert!(text.len() < 2 * 1024 * 1024 + 100);
}

#[test]
fn the_child_starts_no_runtime() {
    // Told to start 64 runtime threads, under its 1 GB memory limit: it
    // starts none, so the limit is all the converter's.
    let out = std::process::Command::new("sh")
        .arg("-c")
        .arg("ulimit -v 1048576; printf '<p>hello child</p>' | TOKIO_WORKER_THREADS=64 \"$0\" html-to-text https://example.com/")
        .arg(exe())
        .output()
        .unwrap();
    assert!(
        out.status.success(),
        "{}",
        String::from_utf8_lossy(&out.stderr)
    );
    assert!(String::from_utf8_lossy(&out.stdout).contains("hello child"));
}

#[tokio::test]
async fn runaway_pages_are_stopped() {
    // Formatting elements rebuilt in every paragraph: a parse quadratic in
    // size, nested as deep as the page is long.
    let mut formatting = String::from("<html><body>");
    for i in 0..60_000 {
        formatting.push_str(&format!("<p><b class=c{i}></p>"));
    }
    for html in [formatting] {
        let started = Instant::now();
        let out = convert_in_child(exe(), html, "https://example.com/").await;
        assert!(out.is_none(), "converted: {:?}", out.map(|t| t.len()));
        assert!(
            started.elapsed() < Duration::from_secs(20),
            "{:?}",
            started.elapsed()
        );
    }
}
