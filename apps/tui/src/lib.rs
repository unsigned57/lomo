#![deny(unsafe_code)]

pub mod cli;
pub mod config;
pub mod content;
pub mod crash;
pub mod drafts;
pub mod edit_flow;
pub mod editor;
pub mod effects;
pub mod error;
pub mod event;
pub mod executor;
pub mod feed_layout;
pub mod filter_controls;
pub mod graphics;
pub mod host;
pub mod i18n;

pub mod input;
pub mod input_update;
pub mod layout;
pub mod logging;
pub mod markdown_view;
pub mod media;
pub mod menu;
pub mod messages;
pub mod model;
pub mod mutations;
pub mod navigation;
pub mod ops;
pub mod overlays;
pub mod queries;
pub mod reader;
pub mod search_view;
pub mod settings;

pub mod stats_draw;
pub mod text_layout;
pub mod ui;
pub mod update;
pub mod video;
pub mod xdg;
