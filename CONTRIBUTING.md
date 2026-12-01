# Contributing to Kumo

Thanks for your interest in Kumo! Bug reports, ideas, translations and code are all welcome.

## Security issues

Please **do not** report vulnerabilities in public issues. Follow [SECURITY.md](SECURITY.md)
instead.

## Bug reports and ideas

Open an [issue](https://github.com/Lilhiath/Kumo/issues) and include:

- the Kumo version (Android Settings → Apps → Kumo) and where you installed it from
  (Google Play or GitHub);
- your Android version and phone model;
- what you did, what you expected and what happened instead;
- for crashes: Kumo can prepare an encrypted error log with no personal data
  (Settings → Report a problem). Never paste message contents, contact names or invite
  links into an issue.

For ideas, explain the problem you want to solve first, then the proposed solution.

## Pull requests

- For anything larger than a small fix, **open an issue first** so we can agree on the
  approach before you spend time on it.
- Keep each pull request focused on one change.
- Follow the existing structure and style (Kotlin, Jetpack Compose). Code comments are in
  English.
- User-facing text goes into string resources, in all six languages (English, Italian,
  Spanish, French, Portuguese, German). If you can't translate, say so and it will be
  handled.
- Before opening the pull request, make sure this passes:

  ```sh
  ./gradlew :app:assembleDebug :app:testDebugUnitTest
  ```

- Never commit keystores, passwords, API keys, private keys or personal data.

Changes to cryptography, the connection protocol, groups or local storage get an extra
careful review. Please explain the reasoning and the security implications in the pull
request description.

## Use of AI tools

Kumo itself was developed with help from an AI assistant (Claude); every change was
reviewed and tested by the developer. The same rules apply to contributions:

- **Disclose it.** If you used AI tools (code assistants, chatbots, etc.) for any part of
  a pull request, say so in the description: which tool, and what it was used for.
- **Understand every line.** You must understand all the code you submit and be able to
  explain it during review. "The AI wrote it" is not an answer.
- **You are responsible.** Test your changes yourself; you are accountable for the
  correctness, security and licensing of what you submit.

Pull requests that hide AI use, or whose author can't explain the code, will be closed.

## License

Kumo is licensed under the [GNU General Public License v3.0](LICENSE). By submitting a
contribution you agree that it is released under the same license, and you confirm that
you have the right to submit it.
