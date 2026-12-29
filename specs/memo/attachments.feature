@android @memo @attachments
Feature: Attaching local media and navigating between the feed and the viewer

  Background:
    Given an empty workspace

  Scenario: Shared memo and media directories show a single durable image memo
    When I use the memo directory for pictures and recordings
    And I start a draft "Photograph in shared storage"
    And I attach "one photo" from the device
    And I choose "Save draft"
    Then the screen shows "image"
    And the screen hides "Image failed to load"
    When I reopen the workspace
    Then exactly one card shows "Photograph in shared storage"
    And the screen shows "image"
    And the screen hides "Image failed to load"

  Scenario: Changing the picture directory preserves the recording directory after a restart
    When I set the "pictures" directory to "photos-first"
    And I set the "recordings" directory to "recordings"
    And I set the "pictures" directory to "photos-next"
    And I reopen the workspace
    And I choose "Settings"
    Then the screen shows "photos-next"
    And the screen shows "recordings"
    And the screen hides "photos-first"

  Scenario: An image group swipes in both directions and links back to its tag from search
    When I set the "pictures" directory to "photos"
    And I return to the feed
    And I start a draft "Two snapshots #journey"
    And I attach "two photos" from the device
    And I choose "Save draft"
    Then the screen shows "image"
    And the screen hides "Image failed to load"
    And the screen hides "Expand"
    When I choose "image"
    Then the screen shows "1 / 2"
    When I swipe "left" in the image viewer
    Then the screen shows "2 / 2"
    When I swipe "right" in the image viewer
    Then the screen shows "1 / 2"
    When I return to the feed
    And I search for "snapshots"
    And I choose "image"
    Then the screen shows "Image viewer"
    When I choose "#journey"
    Then the screen shows "Filtered tag"

  @video_import
  Scenario: A video imported from the picker remains a single playable attachment after restart
    When I set the "pictures" directory to "videos"
    And I return to the feed
    And I start a draft "Walk by the lake"
    And I attach "one video" from the device
    And I choose "Save draft"
    And I reopen the workspace
    Then exactly one card shows "Walk by the lake"
    And the screen shows "Play video"
    And the workspace markdown contains "![video]("

  @video
  Scenario: A paused video retains its position through fullscreen and back
    When I set the "pictures" directory to "clips"
    And I return to the feed
    And I start a draft "Afternoon clip"
    And I attach "one video" from the device
    And I choose "Save draft"
    Then the memo "Afternoon clip" is visible
    When I play the attached video and pause after it advances
    And I choose "Fullscreen"
    Then the screen shows "Exit fullscreen"
    And the video is paused at the same position
    When I go back
    Then the screen hides "Exit fullscreen"
    And the video is paused at the same position
    And the screen hides "Unable to play this video"

  @photo_storage
  Scenario Outline: A saved photo opens immediately in either storage mode
    When I use "<mode>" for photo storage
    And I start a draft "First photograph"
    And I attach "one photo" from the device
    And I choose "Save draft"
    Then the screen shows "image"
    And the screen hides "Image failed to load"
    When I choose "image"
    Then the screen shows "Image viewer"

    Examples:
      | mode           |
      | Yearly folders |
      | Custom folders |
