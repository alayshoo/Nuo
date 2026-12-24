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
