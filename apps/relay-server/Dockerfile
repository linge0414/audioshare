FROM rust:1.85-slim AS builder
WORKDIR /app
COPY Cargo.toml Cargo.lock ./
COPY crates ./crates
COPY apps/relay-server ./apps/relay-server
# Minimal workspace stub so cargo only builds relay-server
RUN cargo build --release --manifest-path apps/relay-server/Cargo.toml

FROM debian:bookworm-slim
RUN apt-get update && apt-get install -y ca-certificates && rm -rf /var/lib/apt/lists/*
COPY --from=builder /app/target/release/audioshare-relay-server /usr/local/bin/audioshare-relay-server
EXPOSE 19001
ENV AUDIOSHARE_RELAY_BIND=0.0.0.0:19001
ENTRYPOINT ["/usr/local/bin/audioshare-relay-server"]
