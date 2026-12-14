# Trigger History

## Purpose

The user wants to see what the app has been asking, in which words, and how each ask ended — for reflection and for spotting when something is wrong — without leaving the app or reading logs. The user also wants Claude to know how each ask ended without the user having to export or report anything, so the history reaches the Worker on its own.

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

### Requirement: The history uploads itself every day

The app SHALL upload its trigger history to the Worker at least once a day without any action from the user, sending every trigger recorded or changed since the last successful upload, and on the first upload every trigger it holds. Each upload SHALL also carry every habit's name, current dedication level, active flag, daily limit and cooldown, and every time window's times and days.

#### Scenario: A normal day
- GIVEN the phone was online and the app fired 4 triggers yesterday
- WHEN the daily upload runs
- THEN the Worker holds those 4 triggers with their outcomes
- AND the user did nothing to make it happen

### Requirement: A missed upload is caught up later

A failed upload SHALL be retried, and nothing SHALL be lost when the phone is offline for several days.

#### Scenario: Offline for three days
- GIVEN the phone was offline for three days
- WHEN it comes back online
- THEN the next upload sends every trigger from those three days

### Requirement: Each uploaded trigger carries its details but no coordinates

Each uploaded trigger SHALL carry its habit name, scheduled time, fired time, outcome, the time the outcome was recorded, whether it came from a time window or an arrival, the location name if any, the resolved activity mode, the dedication level at fire time, the text shown and the presentation style. Location coordinates SHALL NOT be uploaded.

#### Scenario: No coordinates leave the phone
- GIVEN triggers fired on arrival at a saved location
- WHEN they are uploaded
- THEN each carries the location's name
- AND the upload contains no latitude or longitude

### Requirement: The user controls and can see the upload

Settings SHALL show when the history last uploaded and SHALL offer a switch to turn uploading off, on by default. The privacy page SHALL describe what is uploaded.

#### Scenario: Uploading turned off
- GIVEN the user turned uploading off in Settings
- WHEN a day passes
- THEN nothing is uploaded

### Requirement: Claude can read the uploaded history

The Worker SHALL store each token's uploaded history and let a holder of that token read it back, filtered by date range and by habit, through a route that a Claude session can call. A token SHALL read only its own history.

#### Scenario: Claude reads last week
- GIVEN a week of uploaded triggers for a token
- WHEN a session holding that token asks for that week
- THEN it receives those triggers with their outcomes, and the habits and windows from the latest upload

#### Scenario: Another token
- GIVEN two tokens with uploaded history
- WHEN one token asks for history
- THEN it receives only its own
