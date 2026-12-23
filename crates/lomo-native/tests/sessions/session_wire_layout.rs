#[cfg(test)]
mod tests {
    use std::mem::{size_of, size_of_val};

    use boltffi::__private::wire;
    use lomo_native::{SessionCivilDate, SessionDateCount, SessionStatisticsSnapshot};

    fn packed_civil_date(date: SessionCivilDate, out: &mut Vec<u8>) {
        out.extend_from_slice(&date.year.to_le_bytes());
        out.extend_from_slice(&date.month.to_le_bytes());
        out.extend_from_slice(&date.day.to_le_bytes());
    }

    #[test]
    fn packed_statistics_snapshot_decodes_through_the_rust_wire() {
        let as_of = SessionCivilDate {
            year: 2026,
            month: 10,
            day: 13,
        };
        let zone = "Asia/Shanghai";
        let mut bytes = Vec::new();
        bytes.extend_from_slice(&u32::try_from(zone.len()).unwrap_or(u32::MAX).to_le_bytes());
        bytes.extend_from_slice(zone.as_bytes());
        packed_civil_date(as_of, &mut bytes);
        bytes.push(1);
        bytes.extend_from_slice(&90_u32.to_le_bytes());

        let decoded = wire::decode::<SessionStatisticsSnapshot>(&bytes);

        assert!(decoded.is_ok(), "packed snapshot must decode: {decoded:?}");
        if let Ok(snapshot) = decoded {
            assert_eq!(snapshot.zone, zone);
            assert_eq!(snapshot.as_of, as_of);
            assert_eq!(snapshot.recent_days, Some(90));
        }
    }

    #[test]
    fn direct_session_date_records_carry_no_padding() {
        let date = SessionCivilDate {
            year: 2026,
            month: 1,
            day: 2,
        };
        let count = SessionDateCount {
            year: 2026,
            month: 1,
            day: 2,
            count: 3,
        };
        assert_eq!(
            size_of::<SessionCivilDate>(),
            size_of_val(&date.year) + size_of_val(&date.month) + size_of_val(&date.day),
        );
        assert_eq!(
            size_of::<SessionDateCount>(),
            size_of_val(&count.year)
                + size_of_val(&count.month)
                + size_of_val(&count.day)
                + size_of_val(&count.count),
        );
    }
}
