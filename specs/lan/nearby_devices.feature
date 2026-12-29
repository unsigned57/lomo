@android @lan_pair @lan
Feature: Nearby sharing between two devices
  The recipient decides whether a transfer may write to their own workspace.

  Scenario: A rejected photo note can be offered again and a reply survives restart
    Given an empty workspace
    When I use the memo directory for pictures and recordings
    And I start a draft "Seaside photographs"
    And I attach "two photos" from the device
    And I choose "Save draft"
    Then exactly one card shows "Seaside photographs"
    When I open nearby sharing for "Seaside photographs" opposite a second device sharing "Harbour reply"
    Then both devices discover the other by name without listing themselves
    When I request pairing with the second device
    Then both pairing dialogs identify the named peer and show the same six-digit code
    When both users confirm the matching code
    And I offer my photo note and the second user declines
    Then I see the rejection and the other workspace contains neither my note nor its photos
    When I offer my photo note again and the second user accepts
    Then the second user can find one copy with both original photos
    When the second user sends the reply back and I accept it
    Then I can find one copy of the reply
    When both users restart the app
    Then both can still find the exchanged notes with intact attachments
