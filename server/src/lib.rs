//! Nuo server: HTTP API, encrypted vaults, the agent and the LLM gateway, in one process.

pub mod agent;
pub mod api;
pub mod auth;
pub mod calendar;
pub mod chat;
pub mod checks;
pub mod clock;
pub mod compaction;
pub mod config;
pub mod finance;
pub mod fsutil;
pub mod gateway;
pub mod hardening;
pub mod health;
pub mod keys;
pub mod memory;
pub mod notes;
pub mod notifications;
pub mod proposals;
pub mod python;
pub mod readonly;
pub mod search;
pub mod settings;
pub mod tasks;
pub mod user_skills;
pub mod vault;
