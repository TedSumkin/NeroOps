"""Add optimistic versions and a durable replay journal for sync clients."""

import sqlalchemy as sa
from alembic import op

revision = "0002"
down_revision = "0001"
branch_labels = None
depends_on = None


def upgrade() -> None:
    op.add_column("pets", sa.Column("version", sa.Integer(), nullable=False, server_default="1"))
    op.add_column("pets", sa.Column("revision", sa.Integer(), nullable=False, server_default="0"))
    op.add_column("entries", sa.Column("version", sa.Integer(), nullable=False, server_default="1"))
    op.create_table(
        "creations",
        sa.Column("pet_id", sa.String(36), sa.ForeignKey("pets.id"), primary_key=True),
        sa.Column("kind", sa.String(16), primary_key=True),
        sa.Column("object_id", sa.String(36), primary_key=True),
        sa.Column("fingerprint", sa.String(64), nullable=True),
        sa.Column("deleted", sa.Boolean(), nullable=False),
    )
    # Original requests for legacy rows are unknown. Use their stored values on
    # the first replay and capture those values before the first subsequent edit.


def downgrade() -> None:
    op.drop_table("creations")
    op.drop_column("entries", "version")
    op.drop_column("pets", "revision")
    op.drop_column("pets", "version")
