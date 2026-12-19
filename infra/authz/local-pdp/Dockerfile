FROM rust:1.90-bookworm AS build
WORKDIR /build
COPY Cargo.toml ./
COPY src ./src
RUN cargo build --release

FROM debian:bookworm-slim
RUN useradd --system --uid 10001 pdp
WORKDIR /app
COPY --from=build /build/target/release/imaginary-bank-cedar-pdp /app/pdp
USER 10001
EXPOSE 8088
ENTRYPOINT ["/app/pdp"]
