# di

Hand-rolled dependency injection — no framework. `AppContainer` is an interface of lazily-built
singletons (repositories, engines, the database, the BLE connection); `DefaultAppContainer` builds
them. `RacemasterApplication` creates it once; ViewModels resolve it through a factory.

## Structure

| File | Role |
|---|---|
| `AppContainer.kt` | The interface and `DefaultAppContainer`, including the Room database construction and its migration list. |
| `ViewModelFactorySupport.kt` | `CreationExtras.appContainer()`, used by each ViewModel's `Factory`. |

A new repository or engine is added as a member of `AppContainer`, built lazily in
`DefaultAppContainer`, and read by ViewModels through `appContainer()`.

## Connections

Depends on every feature that contributes a singleton. Used by every ViewModel.
