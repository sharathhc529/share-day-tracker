FROM golang:1.25-alpine AS build
WORKDIR /src
COPY . .
RUN CGO_ENABLED=0 go build -o /app .

FROM alpine:3.22
RUN apk add --no-cache ca-certificates
COPY --from=build /app /app
ENV DATA_DIR=/data PORT=8080
EXPOSE 8080
CMD ["/app"]
