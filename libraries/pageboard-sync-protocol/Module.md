# Module pageboard-sync-protocol

The protocol of the synchronization, without the documents: the wire version and routing tag frame
(`WireHello`), operations sealed with keys (`SealedOperation`, `OperationSeal`), the identities of
the devices (`DeviceIdentity`), the replicas bound to their device keys (`Replica`), the invitations
(`Invitation`), the membership signed by the owner (`SignedMembership`) and the transports
(`SyncTransport`, `SyncChannel`, `InMemoryNetwork`).

Each replica created after protocol 8 is derived directly from its device's public key
(`Replica.of(publicKey)`: the first 32 hexadecimal characters of the SHA-256 of
`pageboard-sync/replica|` and the key), so no membership can name a derived replica for another
device. Each store keeps an identity slot of its own (`DeviceIdentity.ofThisDevice(slot)`), and
memberships carry `Member.deviceWritesUpTo` beside legacy UUID replicas (`Member.replica` and
`writesUpTo`) from before protocol 8.

A membership carries what its owner decided beyond the roles: the grants of capabilities to some
members (`Grant`, `Capability`, `Membership.holds`), kept up to their last operation once taken
back, and the shared folders its item is in (`SpaceRef`), which the members take the memberships
of from their owners only. A member granted it may put the item into a folder of its own with a
`Placement`, signed by its device.
