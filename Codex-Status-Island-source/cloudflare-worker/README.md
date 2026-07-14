# Cloudflare relay

This Worker keeps only the latest Codex status. It does not store prompts,
source code, or Codex responses.

## Dashboard deployment (no local download)

1. Sign in to Cloudflare and open **Workers & Pages**.
2. Create a Worker named `codex-status-island`.
3. Select **Continue to project** after the initial deployment.
4. Open **D1 SQL Database**, create a database named `codex-status-island`,
   open its **Console**, and run this SQL:

   ```sql
   CREATE TABLE IF NOT EXISTS status_state (
     id INTEGER PRIMARY KEY,
     status TEXT NOT NULL,
     message TEXT NOT NULL,
     source TEXT NOT NULL,
     updated_at INTEGER NOT NULL
   );
   ```

5. Return to the Worker. Open **Bindings**, add the D1 database with variable
   name `STATUS_DB`, and select the database created above.
6. In **Settings → Variables and Secrets**, add an encrypted secret named
   `STATUSLED_TOKEN`. Use a new random value and keep it private.
7. In the Worker editor, replace the code with `src/index.js` from this folder,
   deploy, and copy the public Worker URL, for example
   `https://codex-status-island.<account>.workers.dev`.

## Connect the project

On both Android devices, enter the copied Worker URL in **Cloudflare 云端地址**
and set the Android connection token to the same value as `STATUSLED_TOKEN`.
Then start the island.

On the computer, activate the existing Python environment and run:

```bash
signal-light configure-mobile \\
  --urls "https://codex-status-island.<account>.workers.dev" \\
  --token "the-same-secret"
