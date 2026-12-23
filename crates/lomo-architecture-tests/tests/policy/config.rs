use yaml_rust2::Yaml;

use super::{Violation, yaml_document};

const REQUIRED_RULES: &[&str] = &[
    "AppSourceBoundary",
    "AppManifestBoundary",
    "DomainLayerIsolation",
    "DataLayerUiDependency",
    "UiComponentsLayerBoundary",
    "NoSourceSuppressions",
    "NoHandwrittenNativeDeclaration",
    "NoMutableFlowExposure",
    "NoSwallowedCancellationInSuspend",
    "NoSwallowedCancellationInPagingSource",
    "ViewModelSingleStateFlow",
    // Audit-derived first-principles invariants (audit I1-I8, C09): these gates convert
    // recurring audit findings into non-excludable source policy.
    "NoMintedIdentity",
    "NoErrorMessageControlFlow",
    "NoPlaceholderCollaborator",
    "NoCapabilitySeam",
    "NoSecretInWorkPayload",
    "NoNamePredicateDelete",
    "NoCorruptionEmptyReset",
    "NoDomainClock",
    "NoConstantStatusValue",
    // UDF payload immutability and read-path purity (quality/udf-contract.md): a state payload
    // reaching the UI is an immutable snapshot, and a flow-producing derivation cannot hide a
    // state write behind downstream observation.
    "NoMutableStatePayload",
    "NoWriteInFlowDerivation",
    "NoInferredMutableStatePayload",
];

pub fn detekt_config_violations(module: &str, source: &str) -> Result<Vec<Violation>, String> {
    let document = yaml_document(source)?;
    let root = document.as_hash().ok_or("config root must be a mapping")?;
    let architecture = root
        .get(&Yaml::String("lomo-architecture".to_owned()))
        .and_then(Yaml::as_hash)
        .ok_or("lomo-architecture ruleset missing")?;
    let registered = registered_rules()?;
    let mut violations = Vec::new();
    validate_activation(module, "lomo-architecture", architecture, &mut violations);
    for name in REQUIRED_RULES {
        if !registered.contains(name) {
            violations.push(Violation::new(
                "detekt-rule-activation",
                module,
                format!("{name} must remain registered"),
            ));
        }
    }
    for key in architecture.keys() {
        let name = key.as_str().ok_or("expected a rule name")?;
        if name != "active" && !registered.contains(name) {
            violations.push(Violation::new(
                "detekt-rule-activation",
                module,
                format!("unknown rule or ruleset option {name}"),
            ));
        }
    }
    for name in registered {
        let rule = architecture.get(&Yaml::String(name.to_owned()));
        // These two visitors only operate on /app/src/ (UdfContractRules.kt).
        if module != "app"
            && matches!(name, "PagingDataCachedIn" | "NoWriteOnlyStateFlow")
            && rule.is_none()
        {
            continue;
        }
        if let Some(options) = rule.and_then(Yaml::as_hash) {
            validate_activation(module, name, options, &mut violations);
        } else {
            violations.push(Violation::new(
                "detekt-rule-activation",
                module,
                format!("missing rule configuration for {name}"),
            ));
        }
    }
    Ok(violations)
}

fn registered_rules() -> Result<std::collections::BTreeSet<&'static str>, String> {
    let provider = include_str!(
        "../../../../apps/android/quality/detekt-rules/src/LomoArchitectureRuleSetProvider.kt"
    );
    let mut names = std::collections::BTreeSet::new();
    for entry in provider.split("RuleName(").skip(1) {
        let (name, _) = entry
            .trim_start()
            .strip_prefix('"')
            .and_then(|literal| literal.split_once('"'))
            .ok_or("expected a literal Detekt rule name")?;
        if !names.insert(name) {
            return Err(format!("duplicate rule registration: {name}"));
        }
    }
    Ok(names)
}

fn validate_activation(
    module: &str,
    name: &str,
    options: &yaml_rust2::yaml::Hash,
    violations: &mut Vec<Violation>,
) {
    if options
        .get(&Yaml::String("active".to_owned()))
        .and_then(Yaml::as_bool)
        != Some(true)
    {
        violations.push(Violation::new(
            "detekt-rule-activation",
            module,
            format!("{name} must remain active"),
        ));
    }
    if let Some(severity) = options.get(&Yaml::String("severity".to_owned()))
        && !matches!(severity.as_str(), Some("error" | "Error"))
    {
        violations.push(Violation::new(
            "detekt-rule-severity",
            module,
            format!("{name} must fail the gate"),
        ));
    }
    if ["includes", "excludes"]
        .iter()
        .any(|key| options.contains_key(&Yaml::String((*key).to_owned())))
    {
        violations.push(Violation::new(
            "detekt-rule-exclusion",
            module,
            format!("{name} cannot filter source paths"),
        ));
    }
}
