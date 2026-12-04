from vis_lang_interface.testing import assert_methods


def test_every_method_has_an_activity(load_entry):
    extension = load_entry()["extension"]
    methods = extension.to_declaration()["groups"][0]["methods"]
    assert_methods([dict(row, name=row["id"]) for row in methods])
