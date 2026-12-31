# User interface

React, Vite and Tailwind. It talks to the platform like any other client: `src/lib/http.ts` contains all requests,
`docs/adr/0002-authentication.md` explains the session.

```bash
npm ci
npm run dev       # http://localhost:3005, uses the platform at BACKEND_URL (http://localhost:8081)
npm test          # the pages with a platform that is played by the tests
npm run lint
npm run build
npm run size      # after a build: how much JavaScript the first page needs, with a limit
```

| Folder | Content |
|---|---|
| `src/lib` | requests, session, formats, schema |
| `src/ui` | controls, tables, dialogs, the chart |
| `src/layout` | menu, footer with the sources of the data, page for errors |
| `src/pages` | one file per page, loaded when it is opened |

Pages show what the platform delivers and nothing else: a page without data says so, and an error shows its reason.
What a person may not do is not shown; the platform checks it again.
