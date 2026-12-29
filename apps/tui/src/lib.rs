#![deny(unsafe_code)]

pub mod cli;
pub mod config;
pub mod content;
pub mod crash;
mod drafts;
mod edit_flow;
mod editor;
pub mod effects;
pub mod error;
pub mod event;
pub mod executor;
pub mod feed_layout;
mod filter_controls;
pub mod graphics;
pub mod host;
pub mod i18n;

pub mod input;
mod input_update;
mod layout;
pub mod logging;
mod markdown_view;
pub mod media;
pub mod menu;
pub mod messages;
pub mod model;
mod mutations;
pub mod navigation;
pub mod ops;
mod overlays;
mod queries;
pub mod reader;
mod search_view;
mod settings;

pub mod stats_draw;
mod text_layout;
pub mod ui;
pub mod update;
mod video;
pub mod xdg;
