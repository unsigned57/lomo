@core @memo @review
Feature: Daily review follows local calendar months

  Background:
    Given an empty workspace
    And these memos were written at the following UTC times:
      | 2021_12_31 | 15:59:59 | Last light    |
      | 2021_12_31 | 16:00:00 | First light   |
      | 2022_01_31 | 16:00:00 | Winter walk   |
      | 2022_02_01 | 07:59:59 | Blue sky      |
      | 2022_02_01 | 08:00:00 | Spring market |
      | 2024_02_29 | 17:00:00 | Leap day      |
      | 2025_07_14 | 12:00:00 | Long beach    |
    When I pin the memo "Winter walk"
    And I reopen the workspace

  Scenario: Reviewing recent months first uses Shanghai midnight and includes leap day
    Then reviewing "recent" first in "Asia/Shanghai" shows these monthly groups in order:
      | Long beach                           |
      | Leap day                             |
      | Blue sky, Winter walk, Spring market |
      | First light                          |
      | Last light                           |

  Scenario: Reviewing the past first uses Los Angeles midnight and keeps pins in their months
    Then reviewing "past" first in "America/Los_Angeles" shows these monthly groups in order:
      | First light, Last light |
      | Winter walk, Blue sky   |
      | Spring market           |
      | Leap day                |
      | Long beach              |
