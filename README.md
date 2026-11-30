[![Buy Me A Coffee](https://www.buymeacoffee.com/assets/img/custom_images/orange_img.png)](https://www.buymeacoffee.com/danielwinks "Buy Me A Coffee") 

All my Hubitat apps, drivers, and libraries.

## OpenChamber deployment manifest

The `hubitat-openchamber.json` manifest is updated automatically for staged Hubitat code definitions under `Apps/` and
`Drivers/` when the repository's pre-commit hook is enabled. The hook ignores tests, libraries, bundles, and Groovy files
without a Hubitat `definition(...)` containing `name` and `namespace`.

Enable the tracked hook once per checkout:

```sh
git config core.hooksPath .githooks
```

## Sonos Advanced Controller

See the [Sonos Advanced Controller guide](https://danielwinks.github.io/Hubitat-Public/) for setup, discovery, device preferences, favorites and playlists, grouping, Rule Machine custom actions, announcements, and troubleshooting.

## Sonos Advanced Controller

See the [Sonos Advanced Controller guide](https://danielwinks.github.io/Hubitat-Public/) for setup, discovery, device preferences, favorites and playlists, grouping, Rule Machine custom actions, announcements, and troubleshooting.
