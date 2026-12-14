# Trigger History

## Purpose

The user wants to see what the app has been asking, in which words, and how each ask ended — for reflection and for spotting when something is wrong — without leaving the app or reading logs. The user also wants to take the full history out of the app, so that it can be analysed elsewhere, for example by Claude.

## Requirements

### Requirement: Recent nudges are listed with their outcomes

The app SHALL list the 20 most recent fired triggers with the text shown and the outcome, each outcome — completed, opened, later, dismissed, expired, still waiting — with its own label. Tapping a row SHALL open the variant view for that trigger.

#### Scenario: Expired and dismissed look different
- GIVEN one trigger was swiped away and another was superseded
- WHEN the recent list is shown
- THEN one reads dismissed and the other expired, with distinct labels

### Requirement: The next check and current readings are visible

The recent list SHALL show when the next scheduled check will run, or that none is scheduled, and the currently resolved activity with the age of the observation behind it, updating live.

#### Scenario: Nothing scheduled
- GIVEN the check chain is not scheduled
- WHEN the recent list is shown
- THEN it reads "not scheduled"

### Requirement: The full history can be exported

The app SHALL let the user export every trigger it has recorded, not only the recent 20, as a single JSON file shared through the Android share sheet. Starting the export SHALL take no more than two taps from the recent list.

#### Scenario: Exporting a long history
- GIVEN the app has recorded 500 triggers
- WHEN the user exports the history from the recent list
- THEN the share sheet opens with one JSON file holding all 500 triggers, with their outcomes

### Requirement: Each exported trigger carries its details but no coordinates

Each exported trigger SHALL carry its habit name, scheduled time, fired time, outcome, the time the outcome was recorded, whether it came from a time window or an arrival, the location name if any, the resolved activity mode, the dedication level at fire time, the text shown and the presentation style. Location coordinates SHALL NOT be included.

#### Scenario: No coordinates leave the phone
- GIVEN triggers fired on arrival at a saved location
- WHEN the history is exported
- THEN each of those triggers carries the location's name
- AND the file contains no latitude or longitude

### Requirement: The export can be read on its own

The export SHALL also include each habit's name, current dedication level, active flag, daily limit and cooldown, and each time window's times and days, so that the file can be read on its own.

#### Scenario: Nothing recorded yet
- GIVEN the app has fired no triggers
- WHEN the user exports the history
- THEN the file is still produced, with an empty trigger list and the current habits and windows
