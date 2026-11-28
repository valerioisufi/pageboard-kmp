# Module pageboard-sync-iroh

The synchronization over the internet: devices reach each other by their key with
[iroh](https://github.com/n0-computer/iroh), directly when the network allows it, through a relay
otherwise. The iroh bridge is a Rust library (`native/iroh-bridge`): JNI on Android
(`pageboard-native-iroh`) and in the desktop jar, a static library on iOS. Without it the module
does nothing, and the devices synchronize on the local network only.

An application uses it through `IrohInternet` (given to `createCollaboration` of
`pageboard-sync-ui`), or directly: `IrohTransport` (a `SyncTransport`) and `IrohSync`, which
connects the members of the shared documents at the addresses they give each other.

`IrohMailboxStore` reaches the store of the changes kept for the devices offline
(`RelayConfig.store`, see `docs/plans/store-and-forward-relay.md`) through the same relays and
token, with an endpoint of its own for each visit (`pageboard/mailbox/1`); `IrohInternet.mailboxStore`
gives it to the applications, and `MailboxVisits` of `pageboard-sync` decides when to visit it.
