# Relay for playing together

Connects two players who are not in the same network. Only needed for the internet:
at home and over Tailscale the devices connect directly.

- `GET /room/CODE?role=host|guest` – WebSocket, two participants per room
- `GET /j/CODE` – invitation page for messenger links

Deploy with `npx wrangler deploy` and build the app with
`-PtogetherRelay=https://<worker>.<account>.workers.dev`.
