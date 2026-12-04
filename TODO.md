
# Electron WebApp
## Fix
[x] App icon is not displayed in window title bar (fixed: BrowserWindow icon = electron/icon.png, favicon = /icon.png, packaged app synced)


## Improvements
[x] remove trace timing in left panel
[x] add refresh button in left panel (already present: Refresh button next to auto-refresh hint)
[x] in right dock, under raw point section, phase analysis section added : detection of different phases in raw trace according to events, speed and delta time between point. Analysis consistency between events, speed and delta time. these phases should be linked to the settings categories (vehicules, walking, stopped) but also to the ensure a temporal continuity of points belonging to this category. This means that we can have many phases of walking between different "stopped" phases. For each phase, supply the mean, median and std dev of delta time between points, and mean, median, std dev of accuracy
Analyse the phase to phase median accuracy to see if there is a correlation between category or phase and accuracy
[x] replace .bat launcher by a true runnable app (.exe) (done: launcher starts the win-unpacked exe)

# later
[] manage access to a true distant Murena workspace with real authentication (WebDAV login) instead of relying on a local mirror folder


# App

## Fix
[x] app does not wake up and use time settings when moving thus to few points are taken in car and by walking (MovementStateMachine with asymmetric hysteresis + TYPE_SIGNIFICANT_MOTION early wake + fixed daemon motion sampling; state persisted and shared between foreground loop and daemon)
[x] the trace refresh still does not work so well. I need to refresh with live mode then come back to trace to see a serie of points that were not in timelin without this operation (poll/refresh trace redraw decoupled from network sync success; event features skipped in trace rendering; timeline listener registered once)


## improvements
[x] add in history the events, like the wake up, manual refreshs, the movements that triggers different samplings, ... (alarm_wake / significant_motion / movement_state events in the RAW trace + diagnostic event log)
[x] It would be good to see in export json the sampling rate applied to each point, and also the points take as coarse, refined so that the multiple points dur to this refinement can be well identified (points stamped with sampling_interval_ms, coarse fixes flagged provisional)

## later
[] make different icons for different users (propose different icons but by defaut use different ones for the different users of a group)
[] see list of people in group and click on one or click on the map
[] make different colors for different groups
[] most of the group administration actions are linked to a group, so, as an admin, i should first pick a group name, and then see actions to do in this group (add,exclude users, delete group). The "join a group" section in the groups panel, which is only information should be removed.
[] in documentation add explanation on the fact that the app is server free and rely on murena workspace, explain why this choice and what it means for group participation.
