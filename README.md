# RBST Advent Calendar

A configurable Paper 26.3 Advent Calendar plugin with SQLite persistence, a 54-slot GUI, daily rewards, hourly announcements and public claim broadcasts.

## Requirements
- Paper-compatible server 26.3 (or a compatible fork)
- **Java 25**. Paper 26.3's current project requirements use Java 25; Java 21 is not sufficient for this server version.
- Maven 3.9+

## Build
Run from this directory:

```bash
mvn clean package
```

The shaded plugin jar will be created in `target/AdventCalendar-1.0.0.jar`. Place it in the server's `plugins/` directory and restart.

## Commands
- `/advent` - open the calendar
- `/advent reload` - reload `config.yml` and `rewards.yml`
- `/advent info <player>` - show how many days a player has claimed
- `/advent reset <player>` - reset a player's claim history

Admin commands require `rbstadvent.admin` (default: op).

## Configuration
- `plugins/RBSTAdventCalendar/config.yml` controls timezone, announcements, messages and GUI materials/slots.
- `plugins/RBSTAdventCalendar/rewards.yml` controls all dates and reward console commands.
- SQLite data is stored in `plugins/RBSTAdventCalendar/advent.db`.

Reward commands are dispatched by the server console on the main thread. Keep command syntax aligned with the installed economy, score, crate and kit plugins.

## Important operational note
The reward commands are external plugin commands, so their success cannot be made part of the SQLite transaction. The plugin records a claim after dispatching all configured commands. If the server crashes during the small interval between command dispatch and saving the claim, staff should inspect the player's inventory/balances before using `/advent reset <player>` to avoid accidentally duplicating a partially delivered reward.

## Date behaviour
The calendar uses the configured timezone (default `Europe/London`) and each reward's explicit date. A missed date expires; it does not shift the player's schedule. The hourly reminder is sent only during configured event dates. The reminder interval is configurable.
