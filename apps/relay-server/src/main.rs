use std::net::SocketAddr;

use audioshare_relay_server::{build_router, RelayState};
use clap::Parser;
use tokio::net::TcpListener;
use tracing::info;

#[derive(Debug, Parser)]
#[command(
    name = "audioshare-relay-server",
    about = "AudioShare self-hosted WSS relay server (1-to-N E2EE fan-out + P2P signaling)"
)]
struct Cli {
    /// Listen address (put behind Caddy/Nginx TLS 443 in production).
    #[arg(short, long, env = "AUDIOSHARE_RELAY_BIND", default_value = "0.0.0.0:19001")]
    bind: SocketAddr,

    /// Pre-shared Access Key to prevent unauthorized relay usage.
    #[arg(short = 'k', long, env = "AUDIOSHARE_ACCESS_KEY")]
    access_key: Option<String>,
}

#[tokio::main]
async fn main() -> Result<(), Box<dyn std::error::Error>> {
    tracing_subscriber::fmt()
        .with_env_filter(
            tracing_subscriber::EnvFilter::try_from_default_env()
                .unwrap_or_else(|_| "info".into()),
        )
        .init();

    let cli = Cli::parse();
    let auth_enabled = cli
        .access_key
        .as_deref()
        .map(|s| !s.trim().is_empty())
        .unwrap_or(false);

    let state = RelayState::new(cli.access_key);
    let app = build_router(state);
    let listener = TcpListener::bind(cli.bind).await?;

    info!(
        bind = %cli.bind,
        auth_enabled,
        "AudioShare Relay Server listening (/ws & /health)"
    );

    axum::serve(
        listener,
        app.into_make_service_with_connect_info::<SocketAddr>(),
    )
        .tcp_nodelay(true)
        .with_graceful_shutdown(async {
            let _ = tokio::signal::ctrl_c().await;
            info!("Shutting down AudioShare Relay Server");
        })
        .await?;

    Ok(())
}
